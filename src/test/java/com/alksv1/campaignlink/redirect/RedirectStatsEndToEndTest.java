package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_stats_e2e;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.cache.lock.enabled=false",
        "campaign-link.stats.async.flush-interval=60s"
})
@AutoConfigureMockMvc
class RedirectStatsEndToEndTest {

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
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private ClickStatsBatchService clickStatsBatchService;

    @Autowired
    private AsyncAggregatingClickEventRecorder asyncClickEventRecorder;

    @Autowired
    private StatsDegradationController statsDegradationController;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private HotkeyDetector hotkeyDetector;

    @Autowired
    private HotkeyPromotionManager hotkeyPromotionManager;

    @Autowired
    private ClickEventMapper clickEventMapper;

    @AfterEach
    void tearDown() {
        statsDegradationController.clearManualOverride();
        asyncClickEventRecorder.flushNow();
        List<String> shortCodes = jdbcTemplate.queryForList("SELECT short_code FROM tracking_link", String.class);
        localRouteCache.evictAll(shortCodes);
        jdbcTemplate.update("DELETE FROM click_stats_minute");
        jdbcTemplate.update("DELETE FROM click_batch_dedup");
        jdbcTemplate.update("DELETE FROM click_event");
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    @Test
    void recordsMultiChannelClicksOn302RedirectsAndIgnores404And410Requests() throws Exception {
        // 1. 创建活动（默认 DRAFT）
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "618 多渠道投放活动",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        // 2. 激活活动
        mvc.perform(put("/api/campaigns/{id}", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "618 多渠道投放活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // 3. 创建 douyin 与 wechat 两条短链（默认 DRAFT）
        MvcResult douyinLinkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "douyin",
                                  "targetUrl": "https://example.com/618?utm_source=douyin"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();
        String douyinBody = douyinLinkResult.getResponse().getContentAsString();
        long douyinLinkId = extractLongField(douyinBody, "id");
        String douyinCode = extractStringField(douyinBody, "shortCode");

        MvcResult wechatLinkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "wechat",
                                  "targetUrl": "https://example.com/618?utm_source=wechat"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();
        String wechatBody = wechatLinkResult.getResponse().getContentAsString();
        long wechatLinkId = extractLongField(wechatBody, "id");
        String wechatCode = extractStringField(wechatBody, "shortCode");

        // 4. 短链未激活时访问返回 410，不得记录点击
        mvc.perform(get("/r/{shortCode}", douyinCode)
                        .header(HttpHeaders.REFERER, "https://www.douyin.com/draft")
                        .header(HttpHeaders.USER_AGENT, "DouyinApp/29.0"))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_ACTIVE"));

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.channelStats").isEmpty());

        // 5. 激活两条短链
        mvc.perform(patch("/api/tracking-links/{id}/status", douyinLinkId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(patch("/api/tracking-links/{id}/status", wechatLinkId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // 6. 正常 302 跳转（douyin 2 次，wechat 1 次）
        mvc.perform(get("/r/{shortCode}", douyinCode)
                        .header(HttpHeaders.REFERER, "https://www.douyin.com/video/1001")
                        .header(HttpHeaders.USER_AGENT, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 Safari/604.1")
                        .header("X-Forwarded-For", "203.0.113.99, 10.0.0.1")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.1");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/618?utm_source=douyin"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(get("/r/{shortCode}", douyinCode)
                        .header(HttpHeaders.REFERER, "https://www.douyin.com/feed")
                        .header(HttpHeaders.USER_AGENT, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 Safari/604.1")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.25");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/618?utm_source=douyin"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(get("/r/{shortCode}", wechatCode)
                        .header(HttpHeaders.REFERER, "https://mp.weixin.qq.com/s/promo")
                        .header(HttpHeaders.USER_AGENT, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0")
                        .header("X-Forwarded-For", "203.0.113.99"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/618?utm_source=wechat"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        // 7. 404（不存在短码）与 410（暂停短链后访问）均不得增加点击数
        mvc.perform(get("/r/NoSuch99"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"));

        mvc.perform(patch("/api/tracking-links/{id}/status", wechatLinkId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"PAUSED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"));

        mvc.perform(get("/r/{shortCode}", wechatCode))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_PAUSED"));

        // 8. 验证 302 热路径未执行同步写库（flushNow 前 click_event 与 click_stats_minute 均为 0）
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_event WHERE campaign_id = ?",
                Integer.class,
                campaignId
        )).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_stats_minute WHERE campaign_id = ?",
                Integer.class,
                campaignId
        )).isZero();

        // 9. 触发异步聚合批次落库并校验统计接口与分钟预聚合表
        asyncClickEventRecorder.flushNow();

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(3))
                .andExpect(jsonPath("$.channelStats.length()").value(2))
                .andExpect(jsonPath("$.channelStats[0].channel").value("douyin"))
                .andExpect(jsonPath("$.channelStats[0].clicks").value(2))
                .andExpect(jsonPath("$.channelStats[1].channel").value("wechat"))
                .andExpect(jsonPath("$.channelStats[1].clicks").value(1));

        List<Map<String, Object>> buckets = jdbcTemplate.queryForList(
                "SELECT tracking_link_id, channel, device_type, browser_type, click_count FROM click_stats_minute WHERE campaign_id = ? ORDER BY channel ASC",
                campaignId
        );
        assertThat(buckets).hasSize(2);
        assertThat(buckets.get(0))
                .containsEntry("TRACKING_LINK_ID", douyinLinkId)
                .containsEntry("CHANNEL", "douyin")
                .containsEntry("DEVICE_TYPE", "MOBILE")
                .containsEntry("BROWSER_TYPE", "SAFARI")
                .containsEntry("CLICK_COUNT", 2L);
        assertThat(buckets.get(1))
                .containsEntry("TRACKING_LINK_ID", wechatLinkId)
                .containsEntry("CHANNEL", "wechat")
                .containsEntry("DEVICE_TYPE", "MOBILE")
                .containsEntry("BROWSER_TYPE", "WECHAT")
                .containsEntry("CLICK_COUNT", 1L);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_event WHERE campaign_id = ?",
                Integer.class,
                campaignId
        )).isZero();
    }

    @Test
    void doesNotRecordClicksWhenCampaignIsExpiredOrInactive() throws Exception {
        MvcResult expiredCampaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "已过期活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-01T00:00:00",
                                  "endAt": "2026-06-10T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long expiredCampaignId = extractLongField(expiredCampaignResult.getResponse().getContentAsString(), "id");

        MvcResult expiredLinkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", expiredCampaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "weibo",
                                  "targetUrl": "https://example.com/expired",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String expiredShortCode = extractStringField(expiredLinkResult.getResponse().getContentAsString(), "shortCode");

        mvc.perform(get("/r/{shortCode}", expiredShortCode))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_EXPIRED"));

        mvc.perform(get("/api/campaigns/{campaignId}/stats", expiredCampaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.channelStats").isEmpty());
    }

    @Test
    void doesNotIncrementStatsOnHeadRequestsWhileGetRequestsRecordNormally() throws Exception {
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "HEAD 探测不计点击活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        MvcResult linkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "wechat",
                                  "targetUrl": "https://example.com/head-check",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String shortCode = extractStringField(linkResult.getResponse().getContentAsString(), "shortCode");

        mvc.perform(head("/r/{shortCode}", shortCode)
                        .header(HttpHeaders.REFERER, "https://example.com/bot")
                        .header(HttpHeaders.USER_AGENT, "UptimeProbe/1.0"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/head-check"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.channelStats").isEmpty());

        mvc.perform(get("/r/{shortCode}", shortCode)
                        .header(HttpHeaders.REFERER, "https://mp.weixin.qq.com/s/real-click")
                        .header(HttpHeaders.USER_AGENT, "MicroMessenger/8.0"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/head-check"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        mvc.perform(head("/r/{shortCode}", shortCode)
                        .header(HttpHeaders.USER_AGENT, "LinkPreviewBot/2.0"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/head-check"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        asyncClickEventRecorder.flushNow();

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(1))
                .andExpect(jsonPath("$.channelStats.length()").value(1))
                .andExpect(jsonPath("$.channelStats[0].channel").value("wechat"))
                .andExpect(jsonPath("$.channelStats[0].clicks").value(1));

        Long aggregatedClicks = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(click_count), 0) FROM click_stats_minute WHERE campaign_id = ?",
                Long.class,
                campaignId
        );
        assertThat(aggregatedClicks).isEqualTo(1L);
        Integer legacyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_event WHERE campaign_id = ?",
                Integer.class,
                campaignId
        );
        assertThat(legacyCount).isZero();
    }

    @Test
    void mergesLiveRedirectClickEventsWithMinuteAggregatedBatchesInCampaignStats() throws Exception {
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "双源合并端到端活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        MvcResult wechatLinkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "wechat",
                                  "targetUrl": "https://example.com/dual-source?utm_source=wechat",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String wechatBody = wechatLinkResult.getResponse().getContentAsString();
        long wechatLinkId = extractLongField(wechatBody, "id");
        String wechatCode = extractStringField(wechatBody, "shortCode");

        MvcResult douyinLinkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "douyin",
                                  "targetUrl": "https://example.com/dual-source?utm_source=douyin",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long douyinLinkId = extractLongField(douyinLinkResult.getResponse().getContentAsString(), "id");

        // 历史明细表 click_event（wechat: 1）
        ClickEvent legacyEvent = new ClickEvent();
        legacyEvent.setCampaignId(campaignId);
        legacyEvent.setTrackingLinkId(wechatLinkId);
        legacyEvent.setShortCode(wechatCode);
        legacyEvent.setChannel("wechat");
        legacyEvent.setClickedAt(FIXED_NOW);
        clickEventMapper.insert(legacyEvent);

        // 真实跳转经异步聚合写入 click_stats_minute（wechat: +2）
        mvc.perform(get("/r/{shortCode}", wechatCode))
                .andExpect(status().isFound());
        mvc.perform(get("/r/{shortCode}", wechatCode))
                .andExpect(status().isFound());
        asyncClickEventRecorder.flushNow();

        // 外部分钟聚合批次写入 click_stats_minute（wechat: +2, douyin: +5）
        clickStatsBatchService.persistBatch(new ClickStatsBatch("e2e-dual-source-001", List.of(
                new ClickStatsBucket(campaignId, wechatLinkId, "wechat", FIXED_NOW, "MOBILE", "WECHAT", 2L),
                new ClickStatsBucket(campaignId, douyinLinkId, "douyin", FIXED_NOW, "MOBILE", "DOUYIN", 5L)
        )));

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(10))
                .andExpect(jsonPath("$.channelStats.length()").value(2))
                .andExpect(jsonPath("$.channelStats[0].channel").value("douyin"))
                .andExpect(jsonPath("$.channelStats[0].clicks").value(5))
                .andExpect(jsonPath("$.channelStats[1].channel").value("wechat"))
                .andExpect(jsonPath("$.channelStats[1].clicks").value(5));
    }

    @Test
    void returns302WithoutErrorsAndShedsStatsWhenDegradationIsForcedToLevel2() throws Exception {
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Level 2 熔断保护端到端活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        MvcResult linkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "douyin",
                                  "targetUrl": "https://example.com/degraded-level2",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String shortCode = extractStringField(linkResult.getResponse().getContentAsString(), "shortCode");

        double beforeDropped = meterRegistry.get(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "dropped_degraded")
                .counter()
                .count();

        statsDegradationController.setManualOverride(StatsDegradationLevel.LEVEL_2);

        for (int i = 0; i < 3; i++) {
            mvc.perform(get("/r/{shortCode}", shortCode)
                            .header(HttpHeaders.USER_AGENT, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 Safari/604.1"))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/degraded-level2"))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        }

        asyncClickEventRecorder.flushNow();

        double afterDropped = meterRegistry.get(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "dropped_degraded")
                .counter()
                .count();
        assertThat(afterDropped - beforeDropped).isEqualTo(3.0);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_stats_minute WHERE campaign_id = ?",
                Integer.class,
                campaignId
        )).isZero();

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.channelStats").isEmpty());
    }

    @Test
    void preservesExactPvWithUnknownUaDimensionsWhenDegradationIsForcedToLevel1() throws Exception {
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Level 1 轻量化降级端到端活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        MvcResult linkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "wechat",
                                  "targetUrl": "https://example.com/degraded-level1",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String shortCode = extractStringField(linkResult.getResponse().getContentAsString(), "shortCode");

        statsDegradationController.setManualOverride(StatsDegradationLevel.LEVEL_1);

        for (int i = 0; i < 10; i++) {
            mvc.perform(get("/r/{shortCode}", shortCode)
                            .header(HttpHeaders.USER_AGENT, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0"))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/degraded-level1"))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        }

        asyncClickEventRecorder.flushNow();

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(10));

        List<Map<String, Object>> buckets = jdbcTemplate.queryForList(
                "SELECT channel, device_type, browser_type, click_count FROM click_stats_minute WHERE campaign_id = ? ORDER BY channel ASC",
                campaignId
        );
        assertThat(buckets).hasSize(2);
        assertThat(buckets).allSatisfy(row -> {
            assertThat(row).containsEntry("DEVICE_TYPE", "UNKNOWN");
            assertThat(row).containsEntry("BROWSER_TYPE", "UNKNOWN");
        });
        assertThat(buckets.get(0))
                .containsEntry("CHANNEL", StatsDegradationLevel.LEVEL_1_UNSAMPLED_CHANNEL)
                .containsEntry("CLICK_COUNT", 9L);
        assertThat(buckets.get(1))
                .containsEntry("CHANNEL", "wechat")
                .containsEntry("CLICK_COUNT", 1L);
    }

    @Test
    void detectsHotShortCodePromotesToHotL1AndExposesViaHotkeysEndpoint() throws Exception {
        MvcResult campaignResult = mvc.perform(post("/api/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "热点探测与晋升端到端活动",
                                  "status": "ACTIVE",
                                  "startAt": "2026-06-14T00:00:00",
                                  "endAt": "2026-06-20T23:59:59"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        long campaignId = extractLongField(campaignResult.getResponse().getContentAsString(), "id");

        MvcResult linkResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "channel": "douyin",
                                  "targetUrl": "https://example.com/e2e-hotkey",
                                  "status": "ACTIVE"
                                }
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String shortCode = extractStringField(linkResult.getResponse().getContentAsString(), "shortCode");

        double promotionsBefore = meterRegistry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC)
                .counter()
                .count();

        // 连续发起 200 次 302 跳转（绝大多数命中 L1 FRESH_HIT，但前置旁路采样仍全部计入 HeavyKeeper）
        for (int i = 0; i < 200; i++) {
            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/e2e-hotkey"));
        }
        hotkeyDetector.flushNow();

        assertThat(hotkeyPromotionManager.isHot(shortCode)).isTrue();

        mvc.perform(get("/api/hotkeys").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.promotionEnabled").value(true))
                .andExpect(jsonPath("$.activeHotCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.hotkeys[0].shortCode").value(shortCode))
                .andExpect(jsonPath("$.hotkeys[0].estimatedCount").value(200))
                .andExpect(jsonPath("$.hotkeys[0].state").value("HOT_L1"))
                .andExpect(jsonPath("$.hotkeys[0].promotedAt").isNotEmpty());

        // 清空本机 L1 后再次访问，触发 HOT_L1 延长逻辑 TTL 回填并递增 l1.promotions 计数
        localRouteCache.evict(shortCode);
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound());

        double promotionsAfter = meterRegistry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC)
                .counter()
                .count();
        assertThat(promotionsAfter - promotionsBefore).isEqualTo(1.0);
    }

    private static long extractLongField(String json, String fieldName) {
        String prefix = "\"" + fieldName + "\":";
        int start = json.indexOf(prefix) + prefix.length();
        int end = start;
        while (end < json.length() && Character.isDigit(json.charAt(end))) {
            end++;
        }
        return Long.parseLong(json.substring(start, end));
    }

    private static String extractStringField(String json, String fieldName) {
        String prefix = "\"" + fieldName + "\":\"";
        int start = json.indexOf(prefix) + prefix.length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
