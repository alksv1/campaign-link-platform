package com.alksv1.campaignlink.stats.support;

import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 异步点击统计二态过载保护控制器（{@link StatsDegradationLevel#NORMAL} / {@link StatsDegradationLevel#SHEDDING}）。
 * <p>
 * 队列水位达到 {@code shedEnterRatio} 或连续分发失败达 {@code consecutiveFailuresToShed} 时立即进入
 * {@link StatsDegradationLevel#SHEDDING} 保护 302 跳转延迟；故障冷却到期或队列回落至滞回阈值以下且满足
 * {@code recoveryCooldown} 后自动恢复 {@link StatsDegradationLevel#NORMAL}（探测失败则立即重新进入保护态）。
 */
@Component
public class StatsDegradationController {

    public static final String LEVEL_METRIC = "campaignlink.stats.degradation.level";
    public static final String TRANSITIONS_METRIC = "campaignlink.stats.degradation.transitions";

    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";
    public static final String REASON_TAG = "reason";

    public static final String REASON_QUEUE_HIGH_WATERMARK = "queue_high_watermark";
    public static final String REASON_QUEUE_RECOVERED = "queue_recovered";
    public static final String REASON_DISPATCH_FAILURE = "dispatch_failure";
    public static final String REASON_FAILURE_COOLDOWN = "failure_cooldown";
    public static final String REASON_MANUAL_OVERRIDE = "manual_override";

    private static final Logger log = LoggerFactory.getLogger(StatsDegradationController.class);

    private final StatsDegradationProperties properties;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final long failureCooldownMillis;
    private final long recoveryCooldownMillis;
    private final Object stateLock = new Object();
    private final ConcurrentMap<TransitionKey, Counter> transitionCounters = new ConcurrentHashMap<>();

    private volatile StatsDegradationLevel autoLevel = StatsDegradationLevel.NORMAL;
    private volatile StatsDegradationLevel manualOverride;
    private volatile StatsDegradationLevel currentLevel;
    private volatile int consecutiveFailures = 0;
    private volatile long failureCircuitOpenUntilMillis = 0L;
    private volatile long lastTransitionMillis;

    public StatsDegradationController(
            StatsDegradationProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.failureCooldownMillis = properties.failureCooldown().toMillis();
        this.recoveryCooldownMillis = properties.recoveryCooldown().toMillis();

        this.manualOverride = properties.forcedLevel();
        this.currentLevel = this.manualOverride != null ? this.manualOverride : StatsDegradationLevel.NORMAL;
        this.lastTransitionMillis = clock.millis();

        Gauge.builder(LEVEL_METRIC, this, controller -> controller.currentLevel().code())
                .description("Current click stats overload guard level (0=NORMAL, 1=SHEDDING)")
                .register(meterRegistry);

        preRegisterTransition(StatsDegradationLevel.NORMAL, StatsDegradationLevel.SHEDDING, REASON_QUEUE_HIGH_WATERMARK);
        preRegisterTransition(StatsDegradationLevel.SHEDDING, StatsDegradationLevel.NORMAL, REASON_QUEUE_RECOVERED);
        preRegisterTransition(StatsDegradationLevel.NORMAL, StatsDegradationLevel.SHEDDING, REASON_DISPATCH_FAILURE);
        preRegisterTransition(StatsDegradationLevel.SHEDDING, StatsDegradationLevel.NORMAL, REASON_FAILURE_COOLDOWN);
    }

    public StatsDegradationLevel evaluate(int queueSize, int queueCapacity) {
        StatsDegradationLevel override = this.manualOverride;
        if (override != null) {
            return override;
        }
        if (!properties.enabled()) {
            return StatsDegradationLevel.NORMAL;
        }

        double fillRatio = computeFillRatio(queueSize, queueCapacity);
        StatsDegradationLevel level = this.autoLevel;
        if (!needsEvaluationUnderLock(level, fillRatio)) {
            return level;
        }

        synchronized (stateLock) {
            override = this.manualOverride;
            if (override != null) {
                return override;
            }
            return evaluateLocked(fillRatio, clock.millis());
        }
    }

    public void recordDispatchSuccess(int queueSize, int queueCapacity) {
        synchronized (stateLock) {
            consecutiveFailures = 0;
            failureCircuitOpenUntilMillis = 0L;
            if (manualOverride != null || !properties.enabled()) {
                return;
            }
            evaluateLocked(computeFillRatio(queueSize, queueCapacity), clock.millis());
        }
    }

    public void recordDispatchFailure(int queueSize, int queueCapacity) {
        if (!properties.enabled()) {
            return;
        }
        synchronized (stateLock) {
            if (manualOverride != null) {
                return;
            }
            consecutiveFailures++;
            if (consecutiveFailures >= properties.consecutiveFailuresToShed()) {
                long now = clock.millis();
                double fillRatio = computeFillRatio(queueSize, queueCapacity);
                failureCircuitOpenUntilMillis = now + failureCooldownMillis;
                if (autoLevel != StatsDegradationLevel.SHEDDING) {
                    transitionAutoLocked(
                            StatsDegradationLevel.NORMAL,
                            StatsDegradationLevel.SHEDDING,
                            REASON_DISPATCH_FAILURE,
                            fillRatio,
                            now
                    );
                } else {
                    lastTransitionMillis = now;
                    log.warn(
                            "统计链路延续过载保护: level={}, reason={}, consecutiveFailures={}, failureCooldownMs={}",
                            StatsDegradationLevel.SHEDDING,
                            REASON_DISPATCH_FAILURE,
                            consecutiveFailures,
                            failureCooldownMillis
                    );
                }
            }
        }
    }

    public void setManualOverride(StatsDegradationLevel level) {
        if (level == null) {
            clearManualOverride();
            return;
        }
        synchronized (stateLock) {
            StatsDegradationLevel previousEffective = this.currentLevel;
            this.manualOverride = level;
            this.currentLevel = level;
            if (previousEffective != level) {
                this.lastTransitionMillis = clock.millis();
                recordTransitionMetric(previousEffective, level, REASON_MANUAL_OVERRIDE);
                log.info("统计链路手动覆盖生效: from={}, to={}", previousEffective, level);
            }
        }
    }

    public void clearManualOverride() {
        synchronized (stateLock) {
            StatsDegradationLevel previousEffective = this.currentLevel;
            this.manualOverride = null;
            StatsDegradationLevel nextEffective = properties.enabled()
                    ? this.autoLevel
                    : StatsDegradationLevel.NORMAL;
            this.currentLevel = nextEffective;
            if (previousEffective != nextEffective) {
                this.lastTransitionMillis = clock.millis();
                recordTransitionMetric(previousEffective, nextEffective, REASON_MANUAL_OVERRIDE);
                log.info("统计链路手动覆盖已清除: from={}, to={}", previousEffective, nextEffective);
            }
        }
    }

    public StatsDegradationLevel currentLevel() {
        return currentLevel;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    private boolean needsEvaluationUnderLock(StatsDegradationLevel level, double fillRatio) {
        if (level == StatsDegradationLevel.NORMAL) {
            return fillRatio >= properties.shedEnterRatio();
        }
        long openUntil = this.failureCircuitOpenUntilMillis;
        if (openUntil > 0L) {
            return clock.millis() >= openUntil;
        }
        return fillRatio <= properties.shedExitRatio()
                && clock.millis() - this.lastTransitionMillis >= recoveryCooldownMillis;
    }

    private StatsDegradationLevel evaluateLocked(double fillRatio, long now) {
        if (fillRatio >= properties.shedEnterRatio()) {
            if (autoLevel != StatsDegradationLevel.SHEDDING) {
                transitionAutoLocked(
                        StatsDegradationLevel.NORMAL,
                        StatsDegradationLevel.SHEDDING,
                        REASON_QUEUE_HIGH_WATERMARK,
                        fillRatio,
                        now
                );
            }
            return this.autoLevel;
        }

        if (autoLevel != StatsDegradationLevel.SHEDDING) {
            return this.autoLevel;
        }

        if (failureCircuitOpenUntilMillis > 0L) {
            if (now < failureCircuitOpenUntilMillis) {
                return this.autoLevel;
            }
            failureCircuitOpenUntilMillis = 0L;
            transitionAutoLocked(
                    StatsDegradationLevel.SHEDDING,
                    StatsDegradationLevel.NORMAL,
                    REASON_FAILURE_COOLDOWN,
                    fillRatio,
                    now
            );
            return this.autoLevel;
        }

        if (fillRatio <= properties.shedExitRatio() && now - lastTransitionMillis >= recoveryCooldownMillis) {
            transitionAutoLocked(
                    StatsDegradationLevel.SHEDDING,
                    StatsDegradationLevel.NORMAL,
                    REASON_QUEUE_RECOVERED,
                    fillRatio,
                    now
            );
        }
        return this.autoLevel;
    }

    private void transitionAutoLocked(
            StatsDegradationLevel from,
            StatsDegradationLevel to,
            String reason,
            double fillRatio,
            long now
    ) {
        this.autoLevel = to;
        this.currentLevel = to;
        this.lastTransitionMillis = now;
        recordTransitionMetric(from, to, reason);
        if (to == StatsDegradationLevel.SHEDDING) {
            log.warn(
                    "统计链路进入过载弃数保护: from={}, to={}, reason={}, fillRatio={}, consecutiveFailures={}",
                    from,
                    to,
                    reason,
                    String.format(Locale.ROOT, "%.3f", fillRatio),
                    consecutiveFailures
            );
        } else {
            log.info(
                    "统计链路退出过载弃数保护: from={}, to={}, reason={}, fillRatio={}",
                    from,
                    to,
                    reason,
                    String.format(Locale.ROOT, "%.3f", fillRatio)
            );
        }
    }

    private void preRegisterTransition(StatsDegradationLevel from, StatsDegradationLevel to, String reason) {
        transitionCounters.computeIfAbsent(new TransitionKey(from, to, reason), this::registerTransitionCounter);
    }

    private void recordTransitionMetric(StatsDegradationLevel from, StatsDegradationLevel to, String reason) {
        transitionCounters.computeIfAbsent(new TransitionKey(from, to, reason), this::registerTransitionCounter).increment();
    }

    private Counter registerTransitionCounter(TransitionKey key) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of click stats overload guard state transitions")
                .tag(FROM_TAG, key.from().tagValue())
                .tag(TO_TAG, key.to().tagValue())
                .tag(REASON_TAG, key.reason())
                .register(meterRegistry);
    }

    private static double computeFillRatio(int queueSize, int queueCapacity) {
        if (queueCapacity <= 0 || queueSize <= 0) {
            return 0.0;
        }
        return (double) queueSize / queueCapacity;
    }

    private record TransitionKey(StatsDegradationLevel from, StatsDegradationLevel to, String reason) {
    }
}
