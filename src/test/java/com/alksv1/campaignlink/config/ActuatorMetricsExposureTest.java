package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.HeavyKeeperHotkeyDetector;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.risk.service.impl.DefaultCampaignBanRegistry;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.ClickStatsBatchServiceImpl;
import com.alksv1.campaignlink.stats.service.impl.ClickStatsRocketMqConsumer;
import com.alksv1.campaignlink.stats.service.impl.RocketMqClickBatchDispatcher;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ActuatorMetricsExposureTest {

    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:actuator_default_exposure_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "management.health.redis.enabled=false",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    @AutoConfigureMockMvc
    class DefaultExposure {

        @Autowired
        private MockMvc mvc;

        @Test
        void exposesHealthByDefaultAndKeepsMetricsClosed() throws Exception {
            mvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));

            mvc.perform(get("/actuator/metrics"))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:actuator_metrics_enabled_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "management.health.redis.enabled=false",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics"
    })
    @AutoConfigureMockMvc
    class MetricsEnabledExposure {

        @Autowired
        private MockMvc mvc;

        @Test
        void exposesMetricsAndCustomMetersWhenIncludedViaEnvPlaceholder() throws Exception {
            mvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));

            mvc.perform(get("/actuator/metrics"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.names", hasItems(
                            LocalRouteCache.REQUESTS_METRIC,
                            LocalRouteCache.EVICT_REQUESTS_METRIC,
                            LocalRouteCache.BACKFILL_SKIPPED_METRIC,
                            LocalRouteCache.SIZE_METRIC,
                            RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC,
                            RedisRouteCache.REQUESTS_METRIC,
                            RedisRouteCache.WRITE_FAILED_METRIC,
                            RedisRouteCache.EVICT_REQUESTS_METRIC,
                            RedisRouteCache.EVICT_FAILED_METRIC,
                            RouteBloomFilter.REQUESTS_METRIC,
                            RouteBloomFilter.WRITE_FAILED_METRIC,
                            RedisCircuitBreaker.STATE_METRIC,
                            RedisCircuitBreaker.CALLS_METRIC,
                            RedisCircuitBreaker.TRANSITIONS_METRIC,
                            RouteDbBacksourceLimiter.IN_FLIGHT_METRIC,
                            RouteDbBacksourceLimiter.REQUESTS_METRIC,
                            AsyncAggregatingClickEventRecorder.EVENTS_METRIC,
                            AsyncAggregatingClickEventRecorder.FLUSHES_METRIC,
                            AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC,
                            StatsDegradationController.LEVEL_METRIC,
                            StatsDegradationController.TRANSITIONS_METRIC,
                            StatsDegradationController.LEVEL1_EVENTS_METRIC,
                            ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC,
                            ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC,
                            HeavyKeeperHotkeyDetector.SAMPLES_METRIC,
                            HeavyKeeperHotkeyDetector.DECAYS_METRIC,
                            HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC,
                            HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC,
                            HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC,
                            DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC,
                            DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC,
                            DefaultHotkeyPromotionManager.TRANSITIONS_METRIC,
                            DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC,
                            DefaultCampaignBanRegistry.BAN_OPERATIONS_METRIC,
                            DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC,
                            DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC,
                            DefaultCampaignBanRegistry.ACTIVE_BAN_COUNT_METRIC
                    )));

            mvc.perform(get("/actuator/metrics/{metric}", LocalRouteCache.REQUESTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(LocalRouteCache.REQUESTS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("hit", "stale_hit", "miss", "bypass")));

            mvc.perform(get("/actuator/metrics/{metric}", RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("success", "discarded", "evicted", "coalesced", "skipped_circuit_open", "rejected_queue_full", "failed")));

            mvc.perform(get("/actuator/metrics/{metric}", RedisRouteCache.REQUESTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RedisRouteCache.REQUESTS_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", RedisCircuitBreaker.STATE_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RedisCircuitBreaker.STATE_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", RouteDbBacksourceLimiter.IN_FLIGHT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", RouteDbBacksourceLimiter.REQUESTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RouteDbBacksourceLimiter.REQUESTS_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", AsyncAggregatingClickEventRecorder.EVENTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(AsyncAggregatingClickEventRecorder.EVENTS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("enqueued", "dropped_queue_full", "dropped_shutdown", "dropped_degraded")));

            mvc.perform(get("/actuator/metrics/{metric}", AsyncAggregatingClickEventRecorder.FLUSHES_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(AsyncAggregatingClickEventRecorder.FLUSHES_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("success", "failed")));

            mvc.perform(get("/actuator/metrics/{metric}", AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", StatsDegradationController.LEVEL_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(StatsDegradationController.LEVEL_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", StatsDegradationController.TRANSITIONS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(StatsDegradationController.TRANSITIONS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='reason')].values[*]",
                            hasItems(
                                    StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK,
                                    StatsDegradationController.REASON_QUEUE_RECOVERED,
                                    StatsDegradationController.REASON_DISPATCH_FAILURE,
                                    StatsDegradationController.REASON_FAILURE_COOLDOWN
                            )));

            mvc.perform(get("/actuator/metrics/{metric}", StatsDegradationController.LEVEL1_EVENTS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(StatsDegradationController.LEVEL1_EVENTS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='channel_mode')].values[*]",
                            hasItems(
                                    StatsDegradationController.CHANNEL_MODE_SAMPLED,
                                    StatsDegradationController.CHANNEL_MODE_UNSAMPLED
                            )));

            mvc.perform(get("/actuator/metrics/{metric}", ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(ClickStatsBatchServiceImpl.BATCH_PERSIST_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("applied", "duplicate", "empty")));

            mvc.perform(get("/actuator/metrics/{metric}", ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(ClickStatsBatchServiceImpl.BATCH_CLICKS_PERSISTED_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", HeavyKeeperHotkeyDetector.SAMPLES_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(HeavyKeeperHotkeyDetector.SAMPLES_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("enqueued", "dropped_queue_full", "dropped_shutdown", "skipped_sampling")));

            mvc.perform(get("/actuator/metrics/{metric}", HeavyKeeperHotkeyDetector.DECAYS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(HeavyKeeperHotkeyDetector.DECAYS_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultHotkeyPromotionManager.ACTIVE_COUNT_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultHotkeyPromotionManager.COOLING_COUNT_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultHotkeyPromotionManager.TRANSITIONS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultHotkeyPromotionManager.TRANSITIONS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='from')].values[*]",
                            hasItems(
                                    HotkeyState.COLD.tagValue(),
                                    HotkeyState.HOT_L1.tagValue(),
                                    HotkeyState.COOLING.tagValue()
                            )))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='to')].values[*]",
                            hasItems(
                                    HotkeyState.COLD.tagValue(),
                                    HotkeyState.HOT_L1.tagValue(),
                                    HotkeyState.COOLING.tagValue()
                            )));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultCampaignBanRegistry.BAN_OPERATIONS_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultCampaignBanRegistry.BAN_OPERATIONS_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='action')].values[*]",
                            hasItems(
                                    DefaultCampaignBanRegistry.ACTION_BLOCK,
                                    DefaultCampaignBanRegistry.ACTION_UNBLOCK
                            )));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", DefaultCampaignBanRegistry.ACTIVE_BAN_COUNT_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(DefaultCampaignBanRegistry.ACTIVE_BAN_COUNT_METRIC));
        }
    }

    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:actuator_rocketmq_metrics_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "management.health.redis.enabled=false",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "MANAGEMENT_ENDPOINTS_INCLUDE=health,metrics",
            "STATS_ROCKETMQ_ENABLED=true"
    })
    @AutoConfigureMockMvc
    class RocketMqMetricsExposure {

        @MockitoBean
        private RocketMqProducerClient producerClient;

        @MockitoBean
        private RocketMqConsumerClient consumerClient;

        @Autowired
        private MockMvc mvc;

        @Test
        void exposesPreRegisteredRocketMqProducerAndConsumerMetrics() throws Exception {
            mvc.perform(get("/actuator/metrics"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.names", hasItems(
                            RocketMqClickBatchDispatcher.PRODUCE_METRIC,
                            RocketMqClickBatchDispatcher.PRODUCE_LATENCY_METRIC,
                            ClickStatsRocketMqConsumer.CONSUME_METRIC,
                            ClickStatsRocketMqConsumer.CONSUME_LATENCY_METRIC
                    )));

            mvc.perform(get("/actuator/metrics/{metric}", RocketMqClickBatchDispatcher.PRODUCE_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RocketMqClickBatchDispatcher.PRODUCE_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("success", "failed")));

            mvc.perform(get("/actuator/metrics/{metric}", RocketMqClickBatchDispatcher.PRODUCE_LATENCY_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(RocketMqClickBatchDispatcher.PRODUCE_LATENCY_METRIC));

            mvc.perform(get("/actuator/metrics/{metric}", ClickStatsRocketMqConsumer.CONSUME_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(ClickStatsRocketMqConsumer.CONSUME_METRIC))
                    .andExpect(jsonPath("$.availableTags[?(@.tag=='result')].values[*]",
                            hasItems("applied", "duplicate", "empty", "retry", "malformed")));

            mvc.perform(get("/actuator/metrics/{metric}", ClickStatsRocketMqConsumer.CONSUME_LATENCY_METRIC))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value(ClickStatsRocketMqConsumer.CONSUME_LATENCY_METRIC));
        }
    }
}
