package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_risk_e2e;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=true",
        "campaign-link.cache.l1.logical-expire-enabled=true",
        "campaign-link.cache.l2.enabled=false"
})
@AutoConfigureMockMvc
class RedirectRiskControlEndToEndTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RedisRouteCache redisRouteCache;

    @MockitoBean
    private RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    @AfterEach
    void tearDown() {
        List<String> shortCodes = jdbcTemplate.queryForList("SELECT short_code FROM short_link", String.class);
        localRouteCache.evictAll(shortCodes);
        jdbcTemplate.update("DELETE FROM click_stats_minute");
        jdbcTemplate.update("DELETE FROM click_batch_dedup");
        jdbcTemplate.update("DELETE FROM click_event");
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM short_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    @Test
    void blockingCampaignEvictsL2L1AndPublishesBroadcastThenReturns410AndRecoversOnUnblock() throws Exception {
        long campaignId = insertCampaign("风控封禁演练活动", "ACTIVE");
        String shortCode = "BlockE2E";
        insertTrackingLink(campaignId, "douyin", shortCode, "https://example.com/landing", "ACTIVE");

        // Warm L1 cache and verify 302
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // Block campaign -> AFTER_COMMIT deletes L2, evicts L1, publishes Pub/Sub broadcast
        mvc.perform(post("/api/campaigns/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"e2e-takedown"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BLOCKED"))
                .andExpect(jsonPath("$.banVersion").value(1));

        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        verify(redisRouteCache).evictAll(List.of(shortCode));
        verify(invalidationBroadcaster).publish(List.of(shortCode));

        // Subsequent redirect misses L1/L2, reads BLOCKED from DB, caches BLOCKED in L1 -> 410 Gone (CAMPAIGN_BLOCKED)
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        LocalRouteCache.LookupResult blockedCached = localRouteCache.lookup(shortCode);
        assertThat(blockedCached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(blockedCached.snapshot().status()).isEqualTo(ShortLinkStatus.BLOCKED);

        // Second request serves 410 directly from L1 without hitting DB again
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

        // Unblock back to ACTIVE -> AFTER_COMMIT evicts cached BLOCKED entry, then 302 recovers cleanly
        mvc.perform(post("/api/campaigns/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.banVersion").value(2));
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        LocalRouteCache.LookupResult activeCached = localRouteCache.lookup(shortCode);
        assertThat(activeCached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(activeCached.snapshot().status()).isEqualTo(ShortLinkStatus.ACTIVE);
    }

    @Test
    void unblockingCampaignToActiveNeverReEnablesIndividuallyDisabledLinks() throws Exception {
        long campaignId = insertCampaign("解封保留禁用态活动", "ACTIVE");

        MvcResult activeResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"douyin","targetUrl":"https://example.com/active-link","status":"ACTIVE"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String activeCode = extractShortCode(activeResult.getResponse().getContentAsString());

        MvcResult disabledResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/disabled-link","status":"DISABLED"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String disabledCode = extractShortCode(disabledResult.getResponse().getContentAsString());

        mvc.perform(get("/r/{shortCode}", activeCode)).andExpect(status().isFound());
        mvc.perform(get("/r/{shortCode}", disabledCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_DISABLED"));

        // Block campaign -> both links become BLOCKED (410 CAMPAIGN_BLOCKED)
        mvc.perform(post("/api/campaigns/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"risk-check"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BLOCKED"));

        mvc.perform(get("/r/{shortCode}", activeCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        mvc.perform(get("/r/{shortCode}", disabledCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

        // Unblock campaign back to ACTIVE -> active link resumes 302 while disabled link remains DISABLED (410)
        mvc.perform(post("/api/campaigns/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(get("/r/{shortCode}", activeCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/active-link"));
        mvc.perform(get("/r/{shortCode}", disabledCode))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_DISABLED"));
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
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
        return link.getId();
    }

    private static String extractShortCode(String json) {
        int keyIndex = json.indexOf("\"shortCode\":\"");
        int start = keyIndex + "\"shortCode\":\"".length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
