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
    void escalatesImmediatelyToLevel1AndRecoversWithHysteresisAndCooldown() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        // 0.59 保持 LEVEL_0；0.60 立即升至 LEVEL_1
        assertThat(controller.evaluate(59, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(gaugeLevel(registry)).isEqualTo(0.0);

        assertThat(controller.evaluate(60, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(gaugeLevel(registry)).isEqualTo(1.0);
        assertThat(transitionCount(registry, "level_0", "level_1", StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK))
                .isEqualTo(1.0);

        // 0.50 处于滞回区间 (0.40, 0.60)，即便冷却时间已过也绝不抖动恢复
        clock.advance(Duration.ofSeconds(10));
        assertThat(controller.evaluate(50, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);

        // 刚达到 0.40 但再测一次冷却边界：先模拟刚升级，未满 5s 冷却不得恢复
        MutableClock clock2 = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry2 = new SimpleMeterRegistry();
        StatsDegradationController controller2 = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry2, clock2
        );
        assertThat(controller2.evaluate(60, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        clock2.advance(Duration.ofMillis(4_999));
        assertThat(controller2.evaluate(40, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);

        clock2.advance(Duration.ofMillis(1));
        assertThat(controller2.evaluate(40, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(gaugeLevel(registry2)).isEqualTo(0.0);
        assertThat(transitionCount(registry2, "level_1", "level_0", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);
    }

    @Test
    void jumpsDirectlyToLevel2AndStepsDownGraduallyThroughLevel1ToLevel0() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        // 直接从 LEVEL_0 跨越到 LEVEL_2
        assertThat(controller.evaluate(85, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(gaugeLevel(registry)).isEqualTo(2.0);
        assertThat(transitionCount(registry, "level_0", "level_2", StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK))
                .isEqualTo(1.0);

        // 冷却未满，即使队列完全清空也保持 LEVEL_2
        clock.advance(Duration.ofSeconds(4));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);

        // 冷却已满但水位 0.51 > 0.50，仍保持 LEVEL_2
        clock.advance(Duration.ofSeconds(2));
        assertThat(controller.evaluate(51, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);

        // 水位 <= 0.50 且冷却满足，严格先回退一级至 LEVEL_1（即便水位已是 0.0）
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(gaugeLevel(registry)).isEqualTo(1.0);
        assertThat(transitionCount(registry, "level_2", "level_1", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);

        // 再次等待 recoveryCooldown 后才回退至 LEVEL_0
        clock.advance(Duration.ofMillis(4_999));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        clock.advance(Duration.ofMillis(1));
        assertThat(controller.evaluate(40, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(gaugeLevel(registry)).isEqualTo(0.0);
        assertThat(transitionCount(registry, "level_1", "level_0", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);
    }

    @Test
    void escalatesFromLevel1ToLevel2ImmediatelyOnQueueSpike() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        assertThat(controller.evaluate(60, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(controller.evaluate(85, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(transitionCount(registry, "level_1", "level_2", StatsDegradationController.REASON_QUEUE_HIGH_WATERMARK))
                .isEqualTo(1.0);
    }

    @Test
    void tripsLevel2OnConsecutiveFailuresProbesAtLevel1AndRecoversAfterSuccess() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        // 第 1、2 次失败保持 LEVEL_0
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(1);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);

        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(2);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);

        // 第 3 次失败触发 LEVEL_2
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(3);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(gaugeLevel(registry)).isEqualTo(2.0);
        assertThat(transitionCount(registry, "level_0", "level_2", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(1.0);

        // failureCooldown 期间即便队列为 0 也保持 LEVEL_2
        clock.advance(Duration.ofSeconds(14));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);

        // 仍在 LEVEL_2 时再次收到分发失败会延续故障保护窗口而不重复累计转移
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.consecutiveFailures()).isEqualTo(4);
        assertThat(transitionCount(registry, "level_0", "level_2", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(1.0);
        clock.advance(Duration.ofSeconds(14));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);

        // 冷却满 15s 后降至 LEVEL_1 探测下游恢复
        clock.advance(Duration.ofSeconds(1));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(gaugeLevel(registry)).isEqualTo(1.0);
        assertThat(transitionCount(registry, "level_2", "level_1", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isEqualTo(1.0);

        // 探测期间由于 consecutiveFailures > 0，即便过了 recoveryCooldown 也不会提前回到 LEVEL_0
        clock.advance(Duration.ofSeconds(10));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);

        // 若探测再次失败，立即重回 LEVEL_2
        controller.recordDispatchFailure(0, 100);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(transitionCount(registry, "level_1", "level_2", StatsDegradationController.REASON_DISPATCH_FAILURE))
                .isEqualTo(1.0);

        // 再等 15s 冷却进入 LEVEL_1 探测
        clock.advance(Duration.ofSeconds(15));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(transitionCount(registry, "level_2", "level_1", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isEqualTo(2.0);

        // 探测成功：清零连续失败，未满 recoveryCooldown 仍保持 LEVEL_1，满冷却后恢复 LEVEL_0
        clock.advance(Duration.ofSeconds(2));
        controller.recordDispatchSuccess(0, 100);
        assertThat(controller.consecutiveFailures()).isZero();
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_1);

        clock.advance(Duration.ofSeconds(3));
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(gaugeLevel(registry)).isEqualTo(0.0);
        assertThat(transitionCount(registry, "level_1", "level_0", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);
    }

    @Test
    void staysAtLevel2WhenFailureCooldownExpiresWhileQueueStillAboveLevel2Watermark() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        controller.recordDispatchFailure(90, 100);
        controller.recordDispatchFailure(90, 100);
        controller.recordDispatchFailure(90, 100);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_2);

        // 故障冷却到期但队列仍 >= 0.85，清除故障熔断标记但因队列压力维持 LEVEL_2
        clock.advance(Duration.ofSeconds(15));
        assertThat(controller.evaluate(90, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(transitionCount(registry, "level_2", "level_1", StatsDegradationController.REASON_FAILURE_COOLDOWN))
                .isZero();

        // 队列回落至 <= 0.50 后可按队列恢复路径步降至 LEVEL_1
        assertThat(controller.evaluate(50, 100)).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(transitionCount(registry, "level_2", "level_1", StatsDegradationController.REASON_QUEUE_RECOVERED))
                .isEqualTo(1.0);
    }

    @Test
    void supportsManualOverrideAndDisabledModeAndLevel1Metrics() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StatsDegradationProperties disabledWithForce = new StatsDegradationProperties(
                false,
                StatsDegradationLevel.LEVEL_2,
                0.60, 0.40, 0.85, 0.50, 0.10, 3,
                Duration.ofSeconds(15), Duration.ofSeconds(5)
        );
        StatsDegradationController controller = new StatsDegradationController(disabledWithForce, registry, clock);

        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(controller.evaluate(0, 100)).isEqualTo(StatsDegradationLevel.LEVEL_2);
        assertThat(gaugeLevel(registry)).isEqualTo(2.0);

        // 清除手动覆盖后，因 enabled=false 保持 LEVEL_0，忽略高水位与失败
        controller.clearManualOverride();
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(transitionCount(registry, "level_2", "level_0", StatsDegradationController.REASON_MANUAL_OVERRIDE))
                .isEqualTo(1.0);
        assertThat(controller.evaluate(95, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        for (int i = 0; i < 5; i++) {
            controller.recordDispatchFailure(95, 100);
        }
        controller.recordDispatchSuccess(0, 100);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(controller.consecutiveFailures()).isZero();

        // 动态设置与重复设置手动覆盖、以及传 null 清除覆盖
        controller.setManualOverride(StatsDegradationLevel.LEVEL_1);
        controller.setManualOverride(StatsDegradationLevel.LEVEL_1);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_1);
        assertThat(transitionCount(registry, "level_0", "level_1", StatsDegradationController.REASON_MANUAL_OVERRIDE))
                .isEqualTo(1.0);

        controller.setManualOverride(null);
        assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(transitionCount(registry, "level_1", "level_0", StatsDegradationController.REASON_MANUAL_OVERRIDE))
                .isEqualTo(1.0);

        // 启用模式下手动覆盖抑制自动评估与失败触发，且零/负队列参数安全处理
        SimpleMeterRegistry enabledRegistry = new SimpleMeterRegistry();
        StatsDegradationController enabledController = new StatsDegradationController(
                StatsDegradationProperties.defaults(), enabledRegistry, clock
        );
        assertThat(enabledController.evaluate(0, 0)).isEqualTo(StatsDegradationLevel.LEVEL_0);
        assertThat(enabledController.evaluate(-5, 100)).isEqualTo(StatsDegradationLevel.LEVEL_0);

        enabledController.setManualOverride(StatsDegradationLevel.LEVEL_0);
        enabledController.recordDispatchFailure(100, 100);
        enabledController.recordDispatchFailure(100, 100);
        enabledController.recordDispatchFailure(100, 100);
        enabledController.recordDispatchSuccess(0, 100);
        assertThat(enabledController.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);
        enabledController.clearManualOverride();
        assertThat(enabledController.currentLevel()).isEqualTo(StatsDegradationLevel.LEVEL_0);

        // Level 1 采样指标验证
        enabledController.recordLevel1Event(true);
        enabledController.recordLevel1Event(false);
        enabledController.recordLevel1Event(false);
        assertThat(enabledRegistry.get(StatsDegradationController.LEVEL1_EVENTS_METRIC)
                .tag(StatsDegradationController.CHANNEL_MODE_TAG, StatsDegradationController.CHANNEL_MODE_SAMPLED)
                .counter().count()).isEqualTo(1.0);
        assertThat(enabledRegistry.get(StatsDegradationController.LEVEL1_EVENTS_METRIC)
                .tag(StatsDegradationController.CHANNEL_MODE_TAG, StatsDegradationController.CHANNEL_MODE_UNSAMPLED)
                .counter().count()).isEqualTo(2.0);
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
