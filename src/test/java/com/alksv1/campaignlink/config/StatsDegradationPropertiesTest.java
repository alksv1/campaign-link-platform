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
        void bindsDefaultPropertiesAndPreRegistersOverloadGuardMeters() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.forcedLevel()).isNull();
            assertThat(properties.shedEnterRatio()).isEqualTo(0.85);
            assertThat(properties.shedExitRatio()).isEqualTo(0.50);
            assertThat(properties.consecutiveFailuresToShed()).isEqualTo(3);
            assertThat(properties.failureCooldown()).isEqualTo(Duration.ofSeconds(15));
            assertThat(properties.recoveryCooldown()).isEqualTo(Duration.ofSeconds(5));

            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(StatsDegradationController.LEVEL_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.find(StatsDegradationController.TRANSITIONS_METRIC)
                    .tag(StatsDegradationController.FROM_TAG, "normal")
                    .tag(StatsDegradationController.TO_TAG, "shedding")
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
            "STATS_DEGRADATION_FORCED_LEVEL=SHEDDING",
            "STATS_DEGRADATION_SHED_ENTER_RATIO=0.90",
            "STATS_DEGRADATION_SHED_EXIT_RATIO=0.60",
            "STATS_DEGRADATION_CONSECUTIVE_FAILURES_TO_SHED=5",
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
            assertThat(properties.forcedLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
            assertThat(properties.shedEnterRatio()).isEqualTo(0.90);
            assertThat(properties.shedExitRatio()).isEqualTo(0.60);
            assertThat(properties.consecutiveFailuresToShed()).isEqualTo(5);
            assertThat(properties.failureCooldown()).isEqualTo(Duration.ofSeconds(30));
            assertThat(properties.recoveryCooldown()).isEqualTo(Duration.ofSeconds(10));

            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
            assertThat(meterRegistry.get(StatsDegradationController.LEVEL_METRIC).gauge().value()).isEqualTo(1.0);
        }
    }

    @Test
    void bindsBlankForcedLevelToNullAndSupportsCaseInsensitiveEnumFormats() {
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

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=shedding")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(StatsDegradationProperties.class).forcedLevel())
                            .isEqualTo(StatsDegradationLevel.SHEDDING);
                });

        runner.withPropertyValues("campaign-link.stats.degradation.forced-level=INVALID_LEVEL")
                .run(context -> assertThat(context).hasFailed());

        StatsConfig.StringToStatsDegradationLevelConverter converter =
                new StatsConfig.StringToStatsDegradationLevelConverter();
        assertThat(converter.convert(null)).isNull();
        assertThat(converter.convert("")).isNull();
        assertThat(converter.convert("   ")).isNull();
        assertThat(converter.convert("normal")).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(converter.convert(" SHEDDING ")).isEqualTo(StatsDegradationLevel.SHEDDING);
    }

    @Test
    void validatesBoundaryAndOrderingInvariants() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(StatsConfig.class);

        runner.withPropertyValues(
                "campaign-link.stats.degradation.enabled=true",
                "campaign-link.stats.degradation.shed-exit-ratio=0.50",
                "campaign-link.stats.degradation.shed-enter-ratio=1.0",
                "campaign-link.stats.degradation.consecutive-failures-to-shed=1",
                "campaign-link.stats.degradation.failure-cooldown=1ms",
                "campaign-link.stats.degradation.recovery-cooldown=0ms"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            StatsDegradationProperties bound = context.getBean(StatsDegradationProperties.class);
            assertThat(bound.shedEnterRatio()).isEqualTo(1.0);
            assertThat(bound.consecutiveFailuresToShed()).isEqualTo(1);
            assertThat(bound.failureCooldown()).isEqualTo(Duration.ofMillis(1));
            assertThat(bound.recoveryCooldown()).isEqualTo(Duration.ZERO);
        });

        runner.withPropertyValues("campaign-link.stats.degradation.shed-enter-ratio=1.01")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.consecutive-failures-to-shed=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.failure-cooldown=0s")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.stats.degradation.recovery-cooldown=-1s")
                .run(context -> assertThat(context).hasFailed());

        Duration okFailure = Duration.ofSeconds(15);
        Duration okRecovery = Duration.ofSeconds(5);

        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, Double.NaN, 0.5, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, Double.POSITIVE_INFINITY, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.0, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.85, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 1.05, 0.5, 3, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.5, 0, okFailure, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.5, 3, null, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.5, 3, Duration.ZERO, okRecovery))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.5, 3, okFailure, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StatsDegradationProperties(true, null, 0.85, 0.5, 3, okFailure, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
