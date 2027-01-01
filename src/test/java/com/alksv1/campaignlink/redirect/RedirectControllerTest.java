package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=false",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.cache.lock.enabled=false",
        "campaign-link.stats.async.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class RedirectControllerTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

    @TestConfiguration
    static class FixedClockConfig {
        @Bean
        @Primary
        Clock fixedTestClock() {
            return Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);
        }
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Environment environment;

    @Autowired
    private RouteDbBacksourceLimiter routeDbBacksourceLimiter;

    @Test
    void redirectsWith302LocationAndNoStoreWhenActiveWithinWindow() throws Exception {
        long campaignId = insertCampaign("双六活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(campaignId, "wechat", "Go302Win", "https://example.com/landing?utm_source=wechat&id=42", "ACTIVE");

        mvc.perform(get("/r/Go302Win"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing?utm_source=wechat&id=42"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    @Test
    void redirectsWith302WhenCampaignHasNoTimeWindow() throws Exception {
        long campaignId = insertCampaign("常驻活动", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "douyin", "NoWin302", "https://example.com/always-on", "ACTIVE");

        mvc.perform(get("/r/NoWin302"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/always-on"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
    }

    @Test
    void returns404ForMissingOrCaseMismatchedShortCodeWithoutLocationHeader() throws Exception {
        long campaignId = insertCampaign("大小写校验活动", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "AbCd1234", "https://example.com/case-sensitive", "ACTIVE");

        mvc.perform(get("/r/AbCd1234"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/case-sensitive"));

        mvc.perform(get("/r/abcd1234"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("abcd1234")));

        mvc.perform(get("/r/NoSuch01"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("NoSuch01")));
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void returns410WhenTrackingLinkIsNotActive(String linkStatus, String expectedCode) throws Exception {
        long campaignId = insertCampaign("短链状态拦截活动", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "Link410A", "https://example.com/should-not-redirect", linkStatus);

        mvc.perform(get("/r/Link410A"))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Gone"))
                .andExpect(jsonPath("$.status").value(410))
                .andExpect(jsonPath("$.code").value(expectedCode))
                .andExpect(jsonPath("$.detail").value(containsString(linkStatus)));
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, CAMPAIGN_NOT_ACTIVE",
            "PAUSED, CAMPAIGN_PAUSED",
            "ENDED, CAMPAIGN_ENDED",
            "BANNED, CAMPAIGN_BANNED"
    })
    void returns410WhenCampaignIsNotActive(String campaignStatus, String expectedCode) throws Exception {
        long campaignId = insertCampaign("活动状态拦截", campaignStatus, null, null);
        insertTrackingLink(campaignId, "wechat", "Camp410A", "https://example.com/should-not-redirect", "ACTIVE");

        mvc.perform(get("/r/Camp410A"))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Gone"))
                .andExpect(jsonPath("$.status").value(410))
                .andExpect(jsonPath("$.code").value(expectedCode))
                .andExpect(jsonPath("$.detail").value(containsString(campaignStatus)));
    }

    @Test
    void returns410WhenCampaignNotStartedOrAlreadyEnded() throws Exception {
        long futureCampaign = insertCampaign("未开始活动", "ACTIVE", FIXED_NOW.plusHours(1), FIXED_NOW.plusDays(2));
        insertTrackingLink(futureCampaign, "wechat", "NotStrt1", "https://example.com/not-started", "ACTIVE");

        mvc.perform(get("/r/NotStrt1"))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Gone"))
                .andExpect(jsonPath("$.status").value(410))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_STARTED"));

        long endedCampaign = insertCampaign("已结束活动", "ACTIVE", FIXED_NOW.minusDays(2), FIXED_NOW.minusHours(1));
        insertTrackingLink(endedCampaign, "wechat", "Expired1", "https://example.com/expired", "ACTIVE");

        mvc.perform(get("/r/Expired1"))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.title").value("Gone"))
                .andExpect(jsonPath("$.status").value(410))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_EXPIRED"));
    }

    @Test
    void reflectsStatusPatchImmediatelyInRedirectBehavior() throws Exception {
        long campaignId = insertCampaign("端到端状态切换活动", "ACTIVE", null, null);

        MvcResult created = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/e2e-redirect"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();

        String location = created.getResponse().getHeader("Location");
        String shortCode = extractShortCode(created.getResponse().getContentAsString());

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_ACTIVE"));

        mvc.perform(patch(location + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/e2e-redirect"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(patch(location + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"PAUSED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_PAUSED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "   ", "short", "zzMiss000001", "bad!code", " AbCd1234", "AbCd1234 ",
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz123"
    })
    void returns404ForMalformedShortCodeWithoutRecordingClicks(String shortCode) throws Exception {
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"));

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM click_event", Integer.class)).isZero();
    }

    @Test
    void normalizesChineseTargetUrlOnCreateAndRedirectsWithPureAsciiLocationHeader() throws Exception {
        long campaignId = insertCampaign("春招活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";

        MvcResult created = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/活动?tag=春招","status":"ACTIVE"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.targetUrl").value(expectedAsciiUrl))
                .andReturn();

        String shortCode = extractShortCode(created.getResponse().getContentAsString());

        MvcResult redirectResult = mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, expectedAsciiUrl))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn();

        String locationHeader = redirectResult.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(locationHeader).isNotNull();
        assertThat(locationHeader.chars().allMatch(ch -> ch >= 0x21 && ch <= 0x7E)).isTrue();
    }

    @Test
    void encodesLegacyNonAsciiDatabaseTargetUrlToAsciiLocationBeforeRecordingClick() throws Exception {
        long campaignId = insertCampaign("历史中文链接活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(campaignId, "wechat", "LegacyCn", "https://example.com/活动?tag=春招", "ACTIVE");
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";

        mvc.perform(get("/r/LegacyCn"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, expectedAsciiUrl))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        Integer clickCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_event WHERE campaign_id = ? AND short_code = ?",
                Integer.class,
                campaignId,
                "LegacyCn"
        );
        assertThat(clickCount).isEqualTo(1);
    }

    @Test
    void ignoresSpoofedXForwardedForUnderDefaultConfigAndRecordsRemoteAddr() throws Exception {
        assertThat(environment.getProperty("server.forward-headers-strategy")).isEqualTo("none");

        long campaignId = insertCampaign("防伪造IP活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(campaignId, "wechat", "NoSpoof1", "https://example.com/no-spoof", "ACTIVE");

        mvc.perform(get("/r/NoSpoof1")
                        .header("X-Forwarded-For", "203.0.113.99")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.77");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/no-spoof"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        String recordedClientIp = jdbcTemplate.queryForObject(
                "SELECT client_ip FROM click_event WHERE campaign_id = ? AND short_code = ?",
                String.class,
                campaignId,
                "NoSpoof1"
        );
        assertThat(recordedClientIp).isEqualTo("198.51.100.77");
    }

    @Test
    void returns503WithRetryAfterAndNoStoreWithoutRecordingClickWhenDbBacksourceLimiterIsExhausted() throws Exception {
        long campaignId = insertCampaign("回源限流降级活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(campaignId, "douyin", "Lim503A1", "https://example.com/limited-target", "ACTIVE");

        List<RouteDbBacksourceLimiter.Permit> heldPermits = new ArrayList<>();
        try {
            for (int i = 0; i < routeDbBacksourceLimiter.maxConcurrent(); i++) {
                heldPermits.add(routeDbBacksourceLimiter.tryAcquire("Hold" + i).orElseThrow());
            }
            assertThat(routeDbBacksourceLimiter.availablePermits()).isZero();

            mvc.perform(get("/r/Lim503A1"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(header().string(HttpHeaders.RETRY_AFTER, String.valueOf(routeDbBacksourceLimiter.retryAfterSeconds())))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                    .andExpect(jsonPath("$.title").value("Service Unavailable"))
                    .andExpect(jsonPath("$.status").value(503))
                    .andExpect(jsonPath("$.code").value(RouteBacksourceOverloadedException.ERROR_CODE))
                    .andExpect(jsonPath("$.detail").value(RouteBacksourceOverloadedException.DEFAULT_MESSAGE));

            mvc.perform(head("/r/Lim503A1"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string(HttpHeaders.RETRY_AFTER, String.valueOf(routeDbBacksourceLimiter.retryAfterSeconds())))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().doesNotExist(HttpHeaders.LOCATION));

            Integer clicksWhileOverloaded = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM click_event WHERE campaign_id = ? AND short_code = ?",
                    Integer.class,
                    campaignId,
                    "Lim503A1"
            );
            assertThat(clicksWhileOverloaded).isZero();
        } finally {
            for (RouteDbBacksourceLimiter.Permit permit : heldPermits) {
                permit.close();
            }
        }

        assertThat(routeDbBacksourceLimiter.inFlight()).isZero();
        assertThat(routeDbBacksourceLimiter.availablePermits()).isEqualTo(routeDbBacksourceLimiter.maxConcurrent());

        // 许可释放后后续请求应立即恢复正常 302 跳转并记录点击
        mvc.perform(get("/r/Lim503A1"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/limited-target"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        Integer clicksAfterRecovery = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_event WHERE campaign_id = ? AND short_code = ?",
                Integer.class,
                campaignId,
                "Lim503A1"
        );
        assertThat(clicksAfterRecovery).isEqualTo(1);
    }

    private long insertCampaign(String name, String status, LocalDateTime startAt, LocalDateTime endAt) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaign.setStartAt(startAt);
        campaign.setEndAt(endAt);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private void insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
        Campaign campaign = campaignMapper.selectById(campaignId);
        MarketingShortLinkStateResolver.ResolvedState resolved =
                MarketingShortLinkStateResolver.resolve(campaign.getStatus(), status);
        ShortLink shortLink = new ShortLink();
        shortLink.setShortCode(shortCode);
        shortLink.setTargetUrl(targetUrl);
        shortLink.setStatus(resolved.status());
        shortLink.setStatusReason(resolved.statusReason());
        shortLink.setValidFrom(campaign.getStartAt());
        shortLink.setValidUntil(campaign.getEndAt());
        shortLink.setAppId("campaign-link");
        shortLink.setBizType("MARKETING");
        shortLink.setBizId(String.valueOf(campaignId));
        shortLink.setSyncVersion(campaign.getSyncVersion());
        shortLinkMapper.insert(shortLink);

        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
    }

    private static String extractShortCode(String json) {
        int keyIndex = json.indexOf("\"shortCode\":\"");
        int start = keyIndex + "\"shortCode\":\"".length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
