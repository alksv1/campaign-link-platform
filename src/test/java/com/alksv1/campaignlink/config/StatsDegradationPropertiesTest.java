package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.stats.config.StatsConfig;
import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StatsDegradationPropertiesTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:stats_degradation_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private StatsDegradationProperties properties;

        @Autowired
        private StatsDegradationController controller;

        @Autowired
        private MeterRegistry meterRegistry;

        @Test
        void bindsDefaultPropertiesAndPreRegistersDegradationMeters() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.forcedLevel()).isNull();
            assertThat(properties.level1EnterRatio()).isEqualTo(0.60);
            assertThat(properties.level1ExitRatio()).isEqualTo(0.40);
            assertThat(properties.level2EnterRatio()).isEqualTo(0.85);
            assertThat(properties.level2ExitRatio()).isEqualTo(0.50);
            assertThat(properties.level1ChannelSampleRate()).isEqualTo(0.10);
            assertThat(properties.consecutiveFailuresToLevel2()).isEqualTo(3);
            assertThat(properties.failureCooldown()).isEqualTo(Duration.ofSeconds(15));
            assertThat(properties.recoveryCooldown()).isEqualTo(Duration.ofSeconds(5));

            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL1_EVENTS_METRIC)
                    .tag(StatsDegradationController.CHANNEL_MODE_TAG, StatsDegradationController.CHANNEL_MODE_SAMPLED)
                    .counter()).isNotNull();
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL1_EVENTS_METRIC)
                    .tag(StatsDegradationController.CHANNEL_MODE_TAG, StatsDegradationController.CHANNEL_MODE_UNSAMPLED)
                    .counter()).isNotNull();
            assertThat(meterRegistry.find(StatsDegradationController.TRANSITIONS_METRIC)
                    .tag(StatsDegradationController.FROM_TAG, "level_0")
                    .tag(StatsDegradationController.TO_TAG, "level_1")
                    .tag(StatsDegradationController.REASON_TAG, StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK)
                    .counter()).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:stats_degradation_override_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "STATS_DEGRADATION_ENABLED=false",
            "STATS_DEGRADATION_FORCED_LEVEL=LEVEL_1",
            "STATS_DEGRADATION_LEVEL1_ENTER_RATIO=0.55",
            "STATS_DEGRADATION_LEVEL1_EXIT_RATIO=0.30",
            "STATS_DEGRADATION_LEVEL2_ENTER_RATIO=0.90",
            "STATS_DEGRADATION_LEVEL2_EXIT_RATIO=0.60",
            "STATS_DEGRADATION_LEVEL1_CHANNEL_SAMPLE_RATE=0.25",
            "STATS_DEGRADATION_CONSECUTIVE_FAILURES_TO_LEVEL2=5",
            "STATS_DEGRADATION_FAILURE_COOLDOWN=30s",
            "STATS_DEGRADATION_RECOVERY_COOLDOWN=10s"
    })
    class EnvOverrideBinding {

        @Autowired
        private StatsDegradationProperties properties;

        @Autowired
        private StatsDegradationController controller;

        @Autowired
        private MeterRegistry meterRegistry;

        @Test
        void bindsAllEnvPlaceholderOverridesAndAppliesForcedLevel() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.forcedLevel()).isEqualTo(StatsDegradationLevel.LEVEL_1);
            assertThat(properties.level1EnterRatio()).isEqualTo(0.55);
            assertThat(properties.level1ExitRatio()).isEqualTo(0.30);
            assertThat(properties.level2EnterRatio()).isEqualTo(0.90);
            assertThat(properties.level2ExitRatio()).isEqualTo(0.60);
            assertThat(properties.level1ChannelSampleRate()).isEqualTo(0.25);
            assertThat(properties.consecutiveFailuresToLevel2()).isEqualTo(5);
            assertThat(properties.failureCooldown()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.recoveryCooldown()).isEqualTo(Duration.ofSeconds(10));

            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_1);
            assertThat(meterRegistry.get(StatsDegradationController.LEVEL_METRIC).gauge().value()).isEqualTo(1.0);
        }
    }

    @Test
    void bindsBlankForcedLevelToNullAndSupportsFlexibleEnumFormats() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(StatsConfig.class);

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(StatsDegradationProperties.class).forcedLevel()).isNull();
                });

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=   ")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(StatsDegradationProperties.class).forcedLevel()).isNull();
                });

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=level-2")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(StatsDegradationProperties.class).forcedLevel())
                            .isEqualTo(StatsDegradationLevel.LEVEL_2);
                });

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=INVALID_LEVEL")
                .run(context -> assertThat(context).hasFailed());

        StatsConfig.StringToStatsDegradationLevelConverter converter =
                new StatsConfig.StringToStatsDegradationLevelConverter();
        assertThat(converter.convert(null)).isNull();
        assertThat(converter.convert("")).isNull();
        assertThat(converter.convert("   ")).isNull();
        assertThat(converter.convert("level_0")).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(converter.convert(" LEVEL-1 ")).isEqualTo(StatsDegradationLevel.LEVEL_1);
    }

    @Test
    void validatesBoundaryAndOrderingInvariantsDuringBindingAndDirectConstruction() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(StatsConfig.class);

        // 有效边界值
        runner.withPropertyValues(
                "campaign-link.stats.degradation.enabled=true",
                "campaign-link.stats.degradation.level1-exit-ratio=0.01",
                "campaign-link.stats.degradation.level1-enter-ratio=0.50",
                "campaign-link.stats.degradation.level2-exit-ratio=0.50",
                "campaign-link.stats.degradation.level2-enter-ratio=1.0",
                "campaign-link.stats.degradation.level1-channel-sample-rate=1.0",
                "campaign-link.stats.degradation.consecutive-failures-to-level2=1",
                "campaign-link.stats.degradation.failure-cooldown=1ms",
                "campaign-link.stats.degradation.recovery-cooldown=0ms"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            StatsDegradationProperties bound = context.getBean(StatsDegradationProperties.class);
            assertThat(bound.level2EnterRatio()).isEqualTo(1.0);
            assertThat(bound.level1ChannelSampleRate()).isEqualTo(1.0);
            assertThat(bound.consecutiveFailuresToLevel2()).isEqualTo(1);
            assertThat(bound.failureCooldown()).isEqualTo(Duration.ofMillis(1));
            assertThat(bound.recoveryCooldown()).isEqualTo(Duration.ZERO);
        });

        // 绑定期非法配置校验
        runner.withPropertyValues("campaign-link.stats.degradation.level1-exit-ratio=0.60")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.level2-enter-ratio=1.01")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.level1-channel-sample-rate=0.0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.consecutive-failures-to-level2=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.failure-cooldown=0s")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.recovery-cooldown=-1s")
                .run(context -> assertThat(context).hasFailed());

        // 直接构造期全量不变式校验
        Duration okFailure = Duration.ofSeconds(15);
        Duration okRecovery = Duration.ofSeconds(5);

        // NaN / Infinity
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, Double.NaN, 0.4, 0.85, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, Double.POSITIVE_INFINITY, 0.85, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, Double.NEGATIVE_INFINITY, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, Double.NaN, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, Double.NaN, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);

        // level1ExitRatio / level1EnterRatio / level2EnterRatio / level2ExitRatio 顺序与范围
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.0, 0.85, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.6, 0.85, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.4, 0.85, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 1.05, 0.5, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.0, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.85, 0.1, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);

        // sampleRate / consecutiveFailures / cooldowns
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.0, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 1.01, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 0, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 3, null, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 3, Duration.ZERO, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 3, Duration.ofSeconds(-1), okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 3, okFailure, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.6, 0.4, 0.85, 0.5, 0.1, 3, okFailure, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
