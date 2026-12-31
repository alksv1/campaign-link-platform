package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.stats.config.StatsConfig;
import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StatsRocketMqPropertiesTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:stats_rocketmq_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private StatsRocketMqProperties properties;

        @Test
        void bindsDefaultPropertiesWithRocketMqDisabled() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.namesrvAddr()).isEqualTo("127.0.0.1:9876");
            assertThat(properties.topic()).isEqualTo("campaign-link-click-stats");
            assertThat(properties.tag()).isEqualTo("batch");
            assertThat(properties.producerGroup()).isEqualTo("campaign-link-stats-producer");
            assertThat(properties.consumerGroup()).isEqualTo("campaign-link-stats-consumer");
            assertThat(properties.consumerEnabled()).isTrue();
            assertThat(properties.sendTimeout()).isEqualTo(Duration.ofMillis(1500));
            assertThat(properties.retryTimesWhenSendFailed()).isZero();
            assertThat(properties.consumeThreadMin()).isEqualTo(2);
            assertThat(properties.consumeThreadMax()).isEqualTo(4);
            assertThat(properties.consumeBatchMaxSize()).isEqualTo(16);
            assertThat(properties.maxReconsumeTimes()).isEqualTo(5);
            assertThat(properties.vipChannelEnabled()).isFalse();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:stats_rocketmq_override_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "STATS_ROCKETMQ_ENABLED=true",
            "STATS_ROCKETMQ_NAMESRV_ADDR=rocketmq-namesrv:9876",
            "STATS_ROCKETMQ_TOPIC=custom-click-stats",
            "STATS_ROCKETMQ_TAG=v2",
            "STATS_ROCKETMQ_PRODUCER_GROUP=custom-producer-group",
            "STATS_ROCKETMQ_CONSUMER_GROUP=custom-consumer-group",
            "STATS_ROCKETMQ_CONSUMER_ENABLED=true",
            "STATS_ROCKETMQ_SEND_TIMEOUT=800ms",
            "STATS_ROCKETMQ_SEND_RETRY_TIMES=2",
            "STATS_ROCKETMQ_CONSUME_THREAD_MIN=3",
            "STATS_ROCKETMQ_CONSUME_THREAD_MAX=6",
            "STATS_ROCKETMQ_CONSUME_BATCH_MAX_SIZE=32",
            "STATS_ROCKETMQ_MAX_RECONSUME_TIMES=8",
            "STATS_ROCKETMQ_VIP_CHANNEL_ENABLED=true"
    })
    class EnvOverrideBinding {

        @MockitoBean
        private RocketMqProducerClient producerClient;

        @MockitoBean
        private RocketMqConsumerClient consumerClient;

        @Autowired
        private StatsRocketMqProperties properties;

        @Test
        void bindsAllEnvPlaceholderOverrides() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.namesrvAddr()).isEqualTo("rocketmq-namesrv:9876");
            assertThat(properties.topic()).isEqualTo("custom-click-stats");
            assertThat(properties.tag()).isEqualTo("v2");
            assertThat(properties.producerGroup()).isEqualTo("custom-producer-group");
            assertThat(properties.consumerGroup()).isEqualTo("custom-consumer-group");
            assertThat(properties.consumerEnabled()).isTrue();
            assertThat(properties.sendTimeout()).isEqualTo(Duration.ofMillis(800));
            assertThat(properties.retryTimesWhenSendFailed()).isEqualTo(2);
            assertThat(properties.consumeThreadMin()).isEqualTo(3);
            assertThat(properties.consumeThreadMax()).isEqualTo(6);
            assertThat(properties.consumeBatchMaxSize()).isEqualTo(32);
            assertThat(properties.maxReconsumeTimes()).isEqualTo(8);
            assertThat(properties.vipChannelEnabled()).isTrue();
        }
    }

    @Test
    void validatesBoundariesDuringBindingAndDirectConstruction() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(StatsConfig.class);

        // Valid boundaries
        runner.withPropertyValues(
                "campaign-link.stats.rocketmq.enabled=false",
                "campaign-link.stats.rocketmq.namesrv-addr=",
                "campaign-link.stats.rocketmq.send-timeout=1ms",
                "campaign-link.stats.rocketmq.retry-times-when-send-failed=5",
                "campaign-link.stats.rocketmq.consume-thread-min=1",
                "campaign-link.stats.rocketmq.consume-thread-max=1",
                "campaign-link.stats.rocketmq.consume-batch-max-size=1",
                "campaign-link.stats.rocketmq.max-reconsume-times=0"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            StatsRocketMqProperties bound = context.getBean(StatsRocketMqProperties.class);
            assertThat(bound.enabled()).isFalse();
            assertThat(bound.sendTimeout()).isEqualTo(Duration.ofMillis(1));
            assertThat(bound.retryTimesWhenSendFailed()).isEqualTo(5);
            assertThat(bound.consumeThreadMin()).isEqualTo(1);
            assertThat(bound.consumeThreadMax()).isEqualTo(1);
            assertThat(bound.consumeBatchMaxSize()).isEqualTo(1);
            assertThat(bound.maxReconsumeTimes()).isZero();
        });

        // Invalid binding values
        runner.withPropertyValues(
                "campaign-link.stats.rocketmq.enabled=true",
                "campaign-link.stats.rocketmq.namesrv-addr=   "
        ).run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.topic= ")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.tag=")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.producer-group=")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.consumer-group=")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.send-timeout=0ms")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.retry-times-when-send-failed=-1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.retry-times-when-send-failed=6")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.consume-thread-min=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues(
                "campaign-link.stats.rocketmq.consume-thread-min=5",
                "campaign-link.stats.rocketmq.consume-thread-max=4"
        ).run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.consume-batch-max-size=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.rocketmq.max-reconsume-times=-1")
                .run(context -> assertThat(context).hasFailed());

        // Direct constructor invariant checks
        Duration okTimeout = Duration.ofMillis(1500);
        assertThat(StatsRocketMqProperties.defaults().enabled()).isFalse();
        assertThat(StatsRocketMqProperties.enabledDefaults().enabled()).isTrue();

        assertThatThrownBy(() -> new StatsRocketMqProperties(true, null, "t", "tag", "pg", "cg", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(true, "  ", "t", "tag", "pg", "cg", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", null, "tag", "pg", "cg", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", " ", "pg", "cg", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "", "cg", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", " ", true, okTimeout, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, null, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, Duration.ZERO, 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, Duration.ofMillis(-1), 0, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, -1, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, 6, 2, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, 0, 0, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, 0, 5, 4, 16, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, 0, 2, 4, 0, 5, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsRocketMqProperties(false, "127.0.0.1:9876", "t", "tag", "pg", "cg", true, okTimeout, 0, 2, 4, 16, -1, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
