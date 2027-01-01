package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.auth.AdminMapper;
import com.alksv1.campaignlink.campaign.auth.AuthConfiguration;
import com.alksv1.campaignlink.campaign.management.CampaignService;
import com.alksv1.campaignlink.campaign.outbox.OutboxMapper;
import com.alksv1.campaignlink.campaign.outbox.OutboxRelayScheduler;
import com.alksv1.campaignlink.campaign.outbox.PolicyPublisher;
import com.alksv1.campaignlink.campaign.stats.StatsController;
import com.alksv1.campaignlink.campaign.stats.StatsReadMapper;
import com.alksv1.campaignlink.campaign.web.ApiException;
import com.alksv1.campaignlink.campaign.web.ApiExceptionHandler;
import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CampaignOpsHardeningTest {

    private static final String TEST_JWT_SECRET = "test-campaign-jwt-signing-secret-with-32-bytes";

    @Test
    void authBootstrapDefaultsToDisabledAndFailsFastOnBlankCredentials() {
        AdminMapper admins = mock(AdminMapper.class);
        ApplicationContextRunner baseRunner = new ApplicationContextRunner()
                .withUserConfiguration(AuthConfiguration.class)
                .withBean(AdminMapper.class, () -> admins)
                .withBean(Clock.class, Clock::systemUTC)
                .withPropertyValues("campaign.auth.secret=" + TEST_JWT_SECRET);

        baseRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ApplicationRunner.class);
        });

        baseRunner.withPropertyValues(
                "campaign.auth.bootstrap.enabled=false",
                "campaign.auth.bootstrap.username=",
                "campaign.auth.bootstrap.password="
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ApplicationRunner.class);
        });

        baseRunner.withPropertyValues(
                "campaign.auth.bootstrap.enabled=true",
                "campaign.auth.bootstrap.username=   ",
                "campaign.auth.bootstrap.password=secret"
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        baseRunner.withPropertyValues(
                "campaign.auth.bootstrap.enabled=true",
                "campaign.auth.bootstrap.username=admin",
                "campaign.auth.bootstrap.password=   "
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        baseRunner.withPropertyValues(
                "campaign.auth.bootstrap.enabled=true",
                "campaign.auth.bootstrap.username=admin",
                "campaign.auth.bootstrap.password=strong-pass"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(ApplicationRunner.class);
            context.getBean(ApplicationRunner.class).run(null);
            verify(admins).insert(eq("admin"), argThat(hash -> hash.startsWith("$2")));
        });
    }

    @Test
    void outboxGaugesUseTtlCacheRefreshOnTransitionsAndSurviveDatabaseErrors() throws Exception {
        OutboxMapper mapper = mock(OutboxMapper.class);
        PolicyPublisher publisher = mock(PolicyPublisher.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(Instant.parse("2026-06-01T10:00:00Z"));
        JsonMapper json = JsonMapper.builder().build();

        when(mapper.count("PENDING")).thenReturn(5L);
        when(mapper.count("DEAD")).thenReturn(1L);

        OutboxRelayScheduler relay = new OutboxRelayScheduler(
                mapper, clock, json, publisher, txManager, metrics, Duration.ofSeconds(10));
        relay.start();

        verify(mapper, times(1)).count("PENDING");
        verify(mapper, times(1)).count("DEAD");

        for (int i = 0; i < 20; i++) {
            assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(5.0);
            assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(1.0);
        }
        verify(mapper, times(1)).count("PENDING");
        verify(mapper, times(1)).count("DEAD");

        // Publish transition refreshes cached counts immediately
        var msg = new BizPolicySyncMessage("evt-1", "default", "MARKETING", "1", 1L,
                ShortLinkPolicyStatus.BLOCKED, null, null, true, clock.instant());
        var event = new OutboxMapper.Event(1L, "evt-1", json.writeValueAsString(msg), 0, 2);
        when(mapper.lockDue(eq("evt-1"), any(), eq(1))).thenReturn(List.of(event));
        when(mapper.count("PENDING")).thenReturn(4L);
        when(mapper.count("DEAD")).thenReturn(1L);

        assertThat(relay.deliver("evt-1")).isTrue();
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(4.0);
        verify(mapper, times(2)).count("PENDING");
        verify(mapper, times(2)).count("DEAD");

        // Dead transition refreshes cached counts immediately
        var deadEvent = new OutboxMapper.Event(2L, "evt-2", json.writeValueAsString(msg), 1, 2);
        when(mapper.lockDue(eq("evt-2"), any(), eq(1))).thenReturn(List.of(deadEvent));
        doThrow(new IllegalStateException("broker down")).when(publisher).publish(any());
        when(mapper.count("PENDING")).thenReturn(3L);
        when(mapper.count("DEAD")).thenReturn(2L);

        assertThat(relay.deliver("evt-2")).isTrue();
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(3.0);
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(2.0);
        verify(mapper, times(3)).count("PENDING");
        verify(mapper, times(3)).count("DEAD");

        // Advancing past TTL triggers one shared lazy refresh across both gauges
        clock.advance(Duration.ofSeconds(11));
        when(mapper.count("PENDING")).thenReturn(2L);
        when(mapper.count("DEAD")).thenReturn(2L);

        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(2.0);
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(2.0);
        verify(mapper, times(4)).count("PENDING");
        verify(mapper, times(4)).count("DEAD");

        // DB failure on expired scrape serves cached values and backs off within TTL
        clock.advance(Duration.ofSeconds(11));
        when(mapper.count("PENDING")).thenThrow(new DataAccessResourceFailureException("db down"));

        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(2.0);
        assertThat(metrics.get("campaign.outbox.dead").gauge().value()).isEqualTo(2.0);
        assertThat(metrics.get("campaign.outbox.pending").gauge().value()).isEqualTo(2.0);
        verify(mapper, times(5)).count("PENDING");

        relay.stop();
    }

    @Test
    void outboxRelayStopDrainsInFlightDeliveryAndRejectsSubsequentWork() throws Exception {
        OutboxMapper mapper = mock(OutboxMapper.class);
        PolicyPublisher publisher = mock(PolicyPublisher.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        SimpleMeterRegistry metrics = new SimpleMeterRegistry();
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC);
        JsonMapper json = JsonMapper.builder().build();

        var msg = new BizPolicySyncMessage("evt-inflight", "default", "MARKETING", "1", 1L,
                ShortLinkPolicyStatus.BLOCKED, null, null, true, clock.instant());
        var event = new OutboxMapper.Event(1L, "evt-inflight", json.writeValueAsString(msg), 0, 3);
        when(mapper.lockDue(eq("evt-inflight"), any(), eq(1))).thenReturn(List.of(event));

        CountDownLatch inPublish = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        doAnswer(inv -> {
            inPublish.countDown();
            assertThat(allowFinish.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(publisher).publish(any());

        OutboxRelayScheduler relay = new OutboxRelayScheduler(
                mapper, clock, json, publisher, txManager, metrics, Duration.ofSeconds(10));
        relay.start();

        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<Boolean> delivery = pool.submit(() -> relay.deliver("evt-inflight"));
            assertThat(inPublish.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> stopping = pool.submit(relay::stop);
            assertThat(stopping.isDone()).isFalse();

            allowFinish.countDown();
            assertThat(delivery.get(5, TimeUnit.SECONDS)).isTrue();
            stopping.get(5, TimeUnit.SECONDS);
        }

        assertThat(relay.isRunning()).isFalse();
        assertThat(relay.deliver("evt-after")).isFalse();
        verify(mapper, never()).lockDue(eq("evt-after"), any(), eq(1));
    }

    @Test
    void statsEndpointsReturn404CampaignNotFoundBeforeQueryingStats() throws Exception {
        StatsReadMapper statsMapper = mock(StatsReadMapper.class);
        CampaignService campaignService = mock(CampaignService.class);
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC);
        when(campaignService.find(999L)).thenThrow(new ApiException(ErrorCode.CAMPAIGN_NOT_FOUND));

        MockMvc mvc = MockMvcBuilders.standaloneSetup(new StatsController(statsMapper, campaignService, clock))
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestIdFilter())
                .build();

        for (String path : List.of(
                "/api/v1/campaigns/999/stats",
                "/api/v1/campaigns/999/stats/links",
                "/api/v1/campaigns/999/stats/trend",
                "/api/v1/campaigns/999/stats/breakdown"
        )) {
            mvc.perform(get(path).header("X-Request-Id", "req-stats-404"))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"))
                    .andExpect(jsonPath("$.requestId").value("req-stats-404"));
        }

        verifyNoInteractions(statsMapper);
    }

    @Test
    void apiExceptionHandlerMapsConflictsDownstreamResponsesAndUnexpectedErrors() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ErrorProbeController())
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestIdFilter())
                .build();

        mvc.perform(get("/probe/duplicate").header("X-Request-Id", "req-409"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_CONFLICT"))
                .andExpect(jsonPath("$.requestId").value("req-409"));

        mvc.perform(get("/probe/missing-param"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/probe/type/not-a-long"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(delete("/probe/duplicate"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists(HttpHeaders.ALLOW))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/probe/downstream/400"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(get("/probe/downstream/404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_FOUND"));

        mvc.perform(get("/probe/downstream/409"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_CONFLICT"));

        mvc.perform(get("/probe/downstream/401"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/probe/downstream/502"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/probe/downstream/503"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/probe/downstream-transport"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/probe/db-outage"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

        mvc.perform(get("/probe/unexpected").header("X-Request-Id", "req-500"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Internal server error"))
                .andExpect(jsonPath("$.requestId").value("req-500"));
    }

    @Test
    void productionYamlEnforcesSafeDefaultsPoolTimeoutsAndExternalizedRocketMqConfig() throws Exception {
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
                .load("campaign-prod", new ClassPathResource("application.yaml"));
        assertThat(loaded).hasSize(1);
        PropertySource<?> yaml = loaded.getFirst();

        assertThat(yaml.getProperty("campaign.auth.bootstrap.enabled"))
                .isEqualTo("${CAMPAIGN_ADMIN_ENABLED:false}");
        assertThat(yaml.getProperty("management.endpoints.web.exposure.include"))
                .isEqualTo("${MANAGEMENT_ENDPOINTS_INCLUDE:health,metrics,prometheus}");
        assertThat(yaml.getProperty("campaign.policy-sync.gauge-cache-ttl"))
                .isEqualTo("${CAMPAIGN_OUTBOX_GAUGE_CACHE_TTL:10s}");
        assertThat(yaml.getProperty("spring.datasource.hikari.maximum-pool-size"))
                .isEqualTo("${HIKARI_MAX_POOL_SIZE:20}");
        assertThat(yaml.getProperty("spring.datasource.hikari.minimum-idle"))
                .isEqualTo("${HIKARI_MIN_IDLE:5}");
        assertThat(yaml.getProperty("spring.datasource.hikari.connection-timeout"))
                .isEqualTo("${HIKARI_CONNECTION_TIMEOUT_MS:3000}");
        assertThat(yaml.getProperty("spring.datasource.hikari.validation-timeout"))
                .isEqualTo("${HIKARI_VALIDATION_TIMEOUT_MS:1500}");
        assertThat(String.valueOf(yaml.getProperty("spring.datasource.url")))
                .contains("connectTimeout=2000")
                .contains("socketTimeout=5000");
        assertThat(yaml.getProperty("campaign.policy-sync.rocketmq.topic"))
                .isEqualTo("${CAMPAIGN_POLICY_SYNC_TOPIC:short-link-policy-sync}");
        assertThat(yaml.getProperty("campaign.policy-sync.rocketmq.producer-group"))
                .isEqualTo("${CAMPAIGN_POLICY_PRODUCER_GROUP:campaign-policy-producer}");
        assertThat(yaml.getProperty("campaign.policy-sync.rocketmq.send-timeout-ms"))
                .isEqualTo("${CAMPAIGN_POLICY_SEND_TIMEOUT_MS:2000}");
        assertThat(yaml.getProperty("campaign.stats.rocketmq.topic"))
                .isEqualTo("${CAMPAIGN_STATS_ROCKETMQ_TOPIC:short-link-click-stats}");
        assertThat(yaml.getProperty("campaign.stats.rocketmq.consumer-group"))
                .isEqualTo("${CAMPAIGN_STATS_CONSUMER_GROUP:campaign-click-stats-consumer}");
        assertThat(yaml.getProperty("campaign.stats.rocketmq.tag"))
                .isEqualTo("${CAMPAIGN_STATS_ROCKETMQ_TAG:MARKETING}");
    }

    @RestController
    @RequestMapping("/probe")
    static class ErrorProbeController {
        @GetMapping("/duplicate")
        String duplicate() {
            throw new DuplicateKeyException("duplicate key");
        }

        @GetMapping("/missing-param")
        String missingParam(@RequestParam String required) {
            return required;
        }

        @GetMapping("/type/{id}")
        String type(@PathVariable long id) {
            return Long.toString(id);
        }

        @GetMapping("/downstream/{status}")
        String downstream(@PathVariable int status) {
            HttpStatus httpStatus = HttpStatus.valueOf(status);
            if (httpStatus.is4xxClientError()) {
                throw HttpClientErrorException.create(httpStatus, httpStatus.getReasonPhrase(),
                        HttpHeaders.EMPTY, null, null);
            }
            throw HttpServerErrorException.create(httpStatus, httpStatus.getReasonPhrase(),
                    HttpHeaders.EMPTY, null, null);
        }

        @GetMapping("/downstream-transport")
        String downstreamTransport() {
            throw new RestClientException("connection refused");
        }

        @GetMapping("/db-outage")
        String dbOutage() {
            throw new DataAccessResourceFailureException("mysql unreachable");
        }

        @GetMapping("/unexpected")
        String unexpected() {
            throw new IllegalStateException("sensitive internal state");
        }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current.get(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
