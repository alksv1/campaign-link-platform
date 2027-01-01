package com.alksv1.campaignlink.shortlink.config;

import com.alksv1.campaignlink.shortlink.click.AsyncAggregatingClickPublisher;
import com.alksv1.campaignlink.shortlink.click.ClickEventsDegradationController;
import com.alksv1.campaignlink.shortlink.click.RocketMqClickStatsBatchDispatcher;
import com.alksv1.campaignlink.shortlink.click.RocketMqProducerClient;
import com.alksv1.campaignlink.shortlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.shortlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.shortlink.sync.PolicySyncRocketMqConsumer;
import com.alksv1.campaignlink.shortlink.sync.RocketMqConsumerClient;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ObservabilityAndOpenApiTest {

    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:obs_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "management.health.redis.enabled=false",
            "management.prometheus.metrics.export.enabled=true",
            "short-link.cache.bloom.warmup-on-startup=false"
    })
    @AutoConfigureMockMvc
    class HealthPrometheusOpenApiAndTimezone {

        @Autowired
        private MockMvc mvc;

        @Autowired
        private Clock clock;

        @Test
        void exposesHealthProbesPrometheusMetricsOpenApiAndScalarUi() throws Exception {
            assertThat(clock.getZone()).isEqualTo(ZoneId.of("Asia/Shanghai"));

            mvc.perform(get("/actuator/health"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));

            mvc.perform(get("/actuator/health/liveness"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));

            mvc.perform(get("/actuator/health/readiness"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"));

            mvc.perform(get("/actuator/metrics"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.names", hasItems(
                            RedirectServiceImpl.REQUESTS_METRIC,
                            RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC,
                            LocalRouteCache.REQUESTS_METRIC,
                            RedisRouteCache.REQUESTS_METRIC,
                            RouteBloomFilter.REQUESTS_METRIC,
                            RouteDbBacksourceLimiter.REQUESTS_METRIC,
                            RouteCacheInvalidationBroadcaster.PUBLISH_METRIC,
                            RedisCircuitBreaker.STATE_METRIC,
                            ClickEventsDegradationController.LEVEL_METRIC
                    )));

            mvc.perform(get("/actuator/prometheus"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("redirect_requests_total")))
                    .andExpect(content().string(containsString("short_link_click_events_degradation_level")))
                    .andExpect(content().string(containsString("resilience4j_circuitbreaker_state")));

            mvc.perform(get("/v3/api-docs"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.openapi").value(startsWith("3.")))
                    .andExpect(jsonPath("$.info.title").value("Short Link Service API"))
                    .andExpect(jsonPath("$.paths['/r/{shortCode}'].get").exists())
                    .andExpect(jsonPath("$.paths['/internal/v1/links'].post").exists())
                    .andExpect(jsonPath("$.paths['/internal/v1/links/{shortCode}'].get").exists())
                    .andExpect(jsonPath("$.paths['/internal/v1/links/{shortCode}/target-url'].put").exists())
                    .andExpect(jsonPath("$.paths['/internal/v1/links/{shortCode}/status'].patch").exists())
                    .andExpect(jsonPath("$.paths['/internal/v1/links/batch-sync'].post").exists());

            MvcResult scalarResult = mvc.perform(get("/scalar")).andReturn();
            int statusCode = scalarResult.getResponse().getStatus();
            if (statusCode >= 300 && statusCode < 400) {
                String location = scalarResult.getResponse().getHeader(HttpHeaders.LOCATION);
                assertThat(location).isNotBlank();
                scalarResult = mvc.perform(get(location)).andExpect(status().isOk()).andReturn();
            } else {
                assertThat(statusCode).isEqualTo(200);
            }
            assertThat(scalarResult.getResponse().getContentAsString()).containsIgnoringCase("scalar");
        }
    }

    @Nested
    @SpringBootTest(properties = {
            "spring.datasource.url=jdbc:h2:mem:obs_rocketmq_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "management.health.redis.enabled=false",
            "short-link.cache.bloom.warmup-on-startup=false",
            "short-link.click-events.mode=rocketmq",
            "short-link.policy-sync.rocketmq.enabled=true"
    })
    @AutoConfigureMockMvc
    class RocketMqEnabledWiring {

        @MockitoBean
        private RocketMqProducerClient producerClient;

        @MockitoBean
        private RocketMqConsumerClient consumerClient;

        @Autowired
        private MockMvc mvc;

        @Test
        void exposesRocketMqClickPublisherAndPolicySyncMetrics() throws Exception {
            mvc.perform(get("/actuator/metrics"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.names", hasItems(
                            AsyncAggregatingClickPublisher.EVENTS_METRIC,
                            AsyncAggregatingClickPublisher.FLUSHES_METRIC,
                            AsyncAggregatingClickPublisher.QUEUE_SIZE_METRIC,
                            RocketMqClickStatsBatchDispatcher.PRODUCE_METRIC,
                            RocketMqClickStatsBatchDispatcher.PRODUCE_LATENCY_METRIC,
                            PolicySyncRocketMqConsumer.CONSUME_METRIC,
                            PolicySyncRocketMqConsumer.CONSUME_LATENCY_METRIC
                    )));
        }
    }
}
