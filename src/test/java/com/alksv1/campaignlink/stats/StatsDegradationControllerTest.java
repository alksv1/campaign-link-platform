package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class StatsDegradationControllerTest {

    @Test
    void entersSheddingImmediatelyOnHighWatermarkAndRecoversWithHysteresisAndCooldown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        assertThat(controller.evaluate(84, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(gaugeLevel(registry)).isEqualTo(0.0);

        assertThat(controller.evaluate(85, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(gaugeLevel(registry)).isEqualTo(1.0);
        assertThat(transitionCount(registry, "normal", "shedding", StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK))
                .isEqualTo(1.0);

        // Cooldown not elapsed -> stays SHEDDING even at 0%
        clock.advance(Duration.ofSeconds(4));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);

        // Cooldown elapsed but fillRatio 0.51 > 0.50 -> stays SHEDDING
        clock.advance(Duration.ofSeconds(2));
        assertThat(controller.evaluate(51, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);

        // fillRatio <= 0.50 and cooldown elapsed -> recovers to NORMAL
        assertThat(controller.evaluate(50, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(gaugeLevel(registry)).isEqualTo(0.0);
        assertThat(transitionCount(registry, "shedding", "normal", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);
    }

    @Test
    void tripsSheddingOnConsecutiveFailuresProbesAfterCooldownAndRecoversOnSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        controller.recordDispatchFailure(0, 100);
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(2);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);

        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(3);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(gaugeLevel(registry)).isEqualTo(1.0);
        assertThat(transitionCount(registry, "normal", "shedding", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(1.0);

        // Within failureCooldown -> stays SHEDDING
        clock.advance(Duration.ofSeconds(14));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);

        // Another failure extends cooldown without double counting transition
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(4);
        assertThat(transitionCount(registry, "normal", "shedding", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(1.0);
        clock.advance(Duration.ofSeconds(14));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);

        // Cooldown expires -> returns to NORMAL to probe downstream
        clock.advance(Duration.ofSeconds(1));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(transitionCount(registry, "shedding", "normal", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isEqualTo(1.0);

        // Probe fails immediately -> re-enters SHEDDING right away
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(transitionCount(registry, "normal", "shedding", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(2.0);

        // Next cooldown expires -> probe succeeds -> resets consecutiveFailures
        clock.advance(Duration.ofSeconds(15));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        controller.recordDispatchSuccess(0, 100);
        assertThat(controller.consecutiveFailures()).isZero();
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);
    }

    @Test
    void staysSheddingWhenFailureCooldownExpiresWhileQueueStillAboveWatermark() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        for (int i = 0; i < 3; i++) {
            controller.recordDispatchFailure(90, 100);
        }
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);

        clock.advance(Duration.ofSeconds(15));
        assertThat(controller.evaluate(90, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(transitionCount(registry, "shedding", "normal", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isZero();

        assertThat(controller.evaluate(50, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(transitionCount(registry, "shedding", "normal", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isEqualTo(1.0);
    }

    @Test
    void supportsManualOverrideAndDisabledMode() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationProperties disabledWithForce = new StatsDegradationProperties(
                false,
                StatsDegradationLevel.SHEDDING,
                0.85, 0.50, 3,
                Duration.ofSeconds(15), Duration.ofSeconds(5)
        );
        StatsDegradationController controller = new StatsDegradationController(disabledWithForce, registry, clock);

        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.SHEDDING);

        controller.clearManualOverride();
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);
        assertThat(controller.evaluate(95, 100)).isEqualTo(StatsDegradationLevel.NORMAL);
        for (int i = 0; i < 5; i++) {
            controller.recordDispatchFailure(95, 100);
        }
        controller.recordDispatchSuccess(0, 100);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);

        controller.setManualOverride(StatsDegradationLevel.SHEDDING);
        controller.setManualOverride(StatsDegradationLevel.SHEDDING);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
        assertThat(transitionCount(registry, "normal", "shedding", StatsDegradationController.REASON_MANUAL_OVERRIDE))
                .isEqualTo(1.0);

        controller.setManualOverride(null);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);
    }

    private static double gaugeLevel(SimpleMeterRegistry registry) {
        return registry.get(StatsDegradationController.LEVEL_METRIC).gauge().value();
    }

    private static double transitionCount(SimpleMeterRegistry registry, String from, String to, String reason) {
        return registry.get(StatsDegradationController.TRANSITIONS_METRIC)
                .tag(StatsDegradationController.FROM_TAG, from)
                .tag(StatsDegradationController.TO_TAG, to)
                .tag(StatsDegradationController.REASON_TAG, reason)
                .counter()
                .count();
    }

    static final class MutableClock extends Clock {

        private final AtomicLong epochMillis;
        private final ZoneId zone;

        MutableClock(Instant initialInstant) {
            this(initialInstant, ZoneOffset.UTC);
        }

        MutableClock(Instant initialInstant, ZoneId zone) {
            this.epochMillis = new AtomicLong(initialInstant.toEpochMilli());
            this.zone = zone;
        }

        void advance(Duration delta) {
            epochMillis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMillis.get());
        }
    }
}
