package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.CampaignLinkPlatformApplication;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.ClickStatsRocketMqConsumer;
import com.alksv1.campaignlink.stats.service.impl.DatabaseClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.DirectClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.impl.RocketMqClickBatchDispatcher;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AsyncStatsConfigTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:async_stats_default_config_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private AsyncStatsProperties properties;

        @Autowired
        private ClickEventRecorder clickEventRecorder;

        @Autowired
        private ClickBatchDispatcher clickBatchDispatcher;

        @Autowired
        private MeterRegistry meterRegistry;

        @Autowired
        private ApplicationContext applicationContext;

        @Test
        void bindsDefaultPropertiesActivatesAsyncRecorderAndRegistersMeters() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.queueCapacity()).isEqualTo(65536);
            assertThat(properties.flushInterval()).isEqualTo(Duration.ofMillis(1000));
            assertThat(properties.maxBatchEvents()).isEqualTo(10000);
            assertThat(properties.maxBatchBuckets()).isEqualTo(500);
            assertThat(properties.shutdownTimeout()).isEqualTo(Duration.ofSeconds(5));

            assertThat(clickEventRecorder).isInstanceOf(AsyncAggregatingClickEventRecorder.class);
            assertThat(((AsyncAggregatingClickEventRecorder) clickEventRecorder).isRunning()).isTrue();
            assertThat(applicationContext.getBeansOfType(DatabaseClickEventRecorder.class)).isEmpty();
            assertThat(clickBatchDispatcher).isInstanceOf(DirectClickBatchDispatcher.class);
            assertThat(applicationContext.getBeansOfType(RocketMqClickBatchDispatcher.class)).isEmpty();
            assertThat(applicationContext.getBeansOfType(ClickStatsRocketMqConsumer.class)).isEmpty();

            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "enqueued").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "dropped_queue_full").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "dropped_shutdown").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.EVENTS_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "dropped_degraded").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.FLUSHES_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "success").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.FLUSHES_METRIC)
                    .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, "failed").counter()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC).gauge().value()).isZero();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:async_stats_override_config_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "STATS_ASYNC_ENABLED=false",
            "STATS_ASYNC_QUEUE_CAPACITY=4096",
            "STATS_ASYNC_FLUSH_INTERVAL=250ms",
            "STATS_ASYNC_MAX_BATCH_EVENTS=2000",
            "STATS_ASYNC_MAX_BATCH_BUCKETS=100",
            "STATS_ASYNC_SHUTDOWN_TIMEOUT=2s"
    })
    class EnvOverridesAndFallbackBinding {

        @Autowired
        private AsyncStatsProperties properties;

        @Autowired
        private ClickEventRecorder clickEventRecorder;

        @Autowired
        private MeterRegistry meterRegistry;

        @Autowired
        private ApplicationContext applicationContext;

        @Test
        void bindsEnvOverridesAndFallsBackToDatabaseRecorderWhenDisabled() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.queueCapacity()).isEqualTo(4096);
            assertThat(properties.flushInterval()).isEqualTo(Duration.ofMillis(250));
            assertThat(properties.maxBatchEvents()).isEqualTo(2000);
            assertThat(properties.maxBatchBuckets()).isEqualTo(100);
            assertThat(properties.shutdownTimeout()).isEqualTo(Duration.ofSeconds(2));

            assertThat(clickEventRecorder).isInstanceOf(DatabaseClickEventRecorder.class);
            assertThat(applicationContext.getBeansOfType(AsyncAggregatingClickEventRecorder.class)).isEmpty();
            assertThat(meterRegistry.find(DatabaseClickEventRecorder.CLICK_RECORD_FAILED_METRIC).counter()).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:async_stats_rocketmq_enabled_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "STATS_ROCKETMQ_ENABLED=true"
    })
    class RocketMqEnabledWiring {

        @MockitoBean
        private RocketMqProducerClient producerClient;

        @MockitoBean
        private RocketMqConsumerClient consumerClient;

        @Autowired
        private AsyncAggregatingClickEventRecorder recorder;

        @Autowired
        private ClickBatchDispatcher clickBatchDispatcher;

        @Autowired
        private ClickStatsRocketMqConsumer consumer;

        @Autowired
        private ApplicationContext applicationContext;

        @Test
        void activatesRocketMqProducerAndConsumerWithStrictLifecyclePhaseOrdering() {
            assertThat(clickBatchDispatcher).isInstanceOf(RocketMqClickBatchDispatcher.class);
            assertThat(applicationContext.getBeansOfType(ClickBatchDispatcher.class)).hasSize(1);
            assertThat(applicationContext.getBeansOfType(DirectClickBatchDispatcher.class)).isEmpty();
            assertThat(consumer).isNotNull();

            RocketMqClickBatchDispatcher producer = (RocketMqClickBatchDispatcher) clickBatchDispatcher;
            assertThat(recorder.isRunning()).isTrue();
            assertThat(producer.isRunning()).isTrue();
            assertThat(consumer.isRunning()).isTrue();

            assertThat(recorder.getPhase()).isEqualTo(0);
            assertThat(producer.getPhase()).isEqualTo(-100);
            assertThat(consumer.getPhase()).isEqualTo(-200);
            assertThat(recorder.getPhase())
                    .isGreaterThan(producer.getPhase())
                    .isGreaterThan(consumer.getPhase());
            assertThat(producer.getPhase()).isGreaterThan(consumer.getPhase());
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:async_stats_rocketmq_producer_only_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "STATS_ROCKETMQ_ENABLED=true",
            "STATS_ROCKETMQ_CONSUMER_ENABLED=false"
    })
    class RocketMqProducerOnlyWiring {

        @MockitoBean
        private RocketMqProducerClient producerClient;

        @Autowired
        private ClickBatchDispatcher clickBatchDispatcher;

        @Autowired
        private ApplicationContext applicationContext;

        @Test
        void activatesProducerOnlyWhenConsumerIsDisabled() {
            assertThat(clickBatchDispatcher).isInstanceOf(RocketMqClickBatchDispatcher.class);
            assertThat(applicationContext.getBeansOfType(DirectClickBatchDispatcher.class)).isEmpty();
            assertThat(applicationContext.getBeansOfType(ClickStatsRocketMqConsumer.class)).isEmpty();
            assertThat(applicationContext.getBeansOfType(RocketMqConsumerClient.class)).isEmpty();
        }
    }

    @Test
    void rejectsOutOfBoundsPropertiesDuringBindingAndDirectConstruction() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class);

        runner.withPropertyValues("campaign-link.stats.async.queue-capacity=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.async.flush-interval=49ms")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.async.max-batch-events=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.async.max-batch-buckets=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.async.shutdown-timeout=99ms")
                .run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.stats.async.enabled=true",
                "campaign-link.stats.async.queue-capacity=1",
                "campaign-link.stats.async.flush-interval=50ms",
                "campaign-link.stats.async.max-batch-events=1",
                "campaign-link.stats.async.max-batch-buckets=1",
                "campaign-link.stats.async.shutdown-timeout=100ms"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            AsyncStatsProperties bound = context.getBean(AsyncStatsProperties.class);
            assertThat(bound.enabled()).isTrue();
            assertThat(bound.queueCapacity()).isEqualTo(1);
            assertThat(bound.flushInterval()).isEqualTo(Duration.ofMillis(50));
            assertThat(bound.maxBatchEvents()).isEqualTo(1);
            assertThat(bound.maxBatchBuckets()).isEqualTo(1);
            assertThat(bound.shutdownTimeout()).isEqualTo(Duration.ofMillis(100));
        });

        assertThatThrownBy(() -> new AsyncStatsProperties(true, 0, Duration.ofMillis(50), 1, 1, Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, Duration.ofMillis(49), 1, 1, Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, null, 1, 1, Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, Duration.ofMillis(50), 0, 1, Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, Duration.ofMillis(50), 1, 0, Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, Duration.ofMillis(50), 1, 1, Duration.ofMillis(99)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncStatsProperties(true, 1, Duration.ofMillis(50), 1, 1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void drainsQueuedClicksToDatabaseBeforeHikariClosesOnSpringContextShutdown() throws Exception {
        String jdbcUrl = "jdbc:h2:mem:async_stats_shutdown_drain_test;MODE=MySQL;DB_CLOSE_DELAY=-1";
        long campaignId;
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(CampaignLinkPlatformApplication.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.datasource.url=" + jdbcUrl,
                        "--spring.datasource.driver-class-name=org.h2.Driver",
                        "--spring.datasource.username=sa",
                        "--spring.datasource.password=",
                        "--campaign-link.cache.bloom.warmup-on-startup=false",
                        "--campaign-link.stats.async.flush-interval=60s"
                )) {
            CampaignMapper campaignMapper = context.getBean(CampaignMapper.class);
            TrackingLinkMapper trackingLinkMapper = context.getBean(TrackingLinkMapper.class);
            ClickEventRecorder recorder = context.getBean(ClickEventRecorder.class);

            Campaign campaign = new Campaign();
            campaign.setName("优雅停机排空验证活动");
            campaignMapper.insert(campaign);
            campaignId = campaign.getId();

            TrackingLink link = new TrackingLink();
            link.setCampaignId(campaignId);
            link.setChannel("wechat");
            link.setShortCode("ShutDr01");
            link.setTargetUrl("https://example.com/shutdown-drain");
            link.setStatus("ACTIVE");
            trackingLinkMapper.insert(link);

            for (int i = 0; i < 3; i++) {
                recorder.record(new ClickEventRecordCommand(
                        campaignId,
                        link.getId(),
                        link.getShortCode(),
                        link.getChannel(),
                        null,
                        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0",
                        null
                ));
            }
        }

        // 上下文关闭且 HikariCP 已销毁后，直连 H2 内存库校验 3 次点击已全部落入 click_stats_minute
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "sa", "");
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT COALESCE(SUM(click_count), 0) FROM click_stats_minute WHERE campaign_id = ?")) {
            ps.setLong(1, campaignId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isEqualTo(3L);
            }
            connection.createStatement().execute("SHUTDOWN");
        }
    }

    @Configuration
    @EnableConfigurationProperties(AsyncStatsProperties.class)
    static class PropertiesOnlyConfig {
    }
}
