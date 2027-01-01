package com.alksv1.campaignlink.shortlink.click;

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

@Component
public class ClickEventsDegradationController {

    public static final String LEVEL_METRIC = "short_link.click_events.degradation.level";
    public static final String TRANSITIONS_METRIC = "short_link.click_events.degradation.transitions";

    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";
    public static final String REASON_TAG = "reason";

    public static final String REASON_QUEUE_HIGH_WATERMARK = "queue_high_watermark";
    public static final String REASON_QUEUE_RECOVERED = "queue_recovered";
    public static final String REASON_DISPATCH_FAILURE = "dispatch_failure";
    public static final String REASON_FAILURE_COOLDOWN = "failure_cooldown";
    public static final String REASON_MANUAL_OVERRIDE = "manual_override";

    private static final Logger log = LoggerFactory.getLogger(ClickEventsDegradationController.class);

    private final ClickEventsDegradationProperties properties;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final long failureCooldownMillis;
    private final long recoveryCooldownMillis;
    private final Object stateLock = new Object();
    private final ConcurrentMap<TransitionKey, Counter> transitionCounters = new ConcurrentHashMap<>();

    private volatile ClickEventsDegradationLevel autoLevel = ClickEventsDegradationLevel.NORMAL;
    private volatile ClickEventsDegradationLevel manualOverride;
    private volatile ClickEventsDegradationLevel currentLevel;
    private volatile int consecutiveFailures = 0;
    private volatile long failureCircuitOpenUntilMillis = 0L;
    private volatile long lastTransitionMillis;

    public ClickEventsDegradationController(
            ClickEventsDegradationProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.failureCooldownMillis = properties.failureCooldown().toMillis();
        this.recoveryCooldownMillis = properties.recoveryCooldown().toMillis();

        this.manualOverride = properties.forcedLevel();
        this.currentLevel = this.manualOverride != null ? this.manualOverride : ClickEventsDegradationLevel.NORMAL;
        this.lastTransitionMillis = clock.millis();

        Gauge.builder(LEVEL_METRIC, this, controller -> controller.currentLevel().code())
                .description("Current click events overload guard level (0=NORMAL, 1=SHEDDING)")
                .register(meterRegistry);

        preRegisterTransition(ClickEventsDegradationLevel.NORMAL, ClickEventsDegradationLevel.SHEDDING, REASON_QUEUE_HIGH_WATERMARK);
        preRegisterTransition(ClickEventsDegradationLevel.SHEDDING, ClickEventsDegradationLevel.NORMAL, REASON_QUEUE_RECOVERED);
        preRegisterTransition(ClickEventsDegradationLevel.NORMAL, ClickEventsDegradationLevel.SHEDDING, REASON_DISPATCH_FAILURE);
        preRegisterTransition(ClickEventsDegradationLevel.SHEDDING, ClickEventsDegradationLevel.NORMAL, REASON_FAILURE_COOLDOWN);
    }

    public ClickEventsDegradationLevel evaluate(int queueSize, int queueCapacity) {
        ClickEventsDegradationLevel override = this.manualOverride;
        if (override != null) {
            return override;
        }
        if (!properties.enabled()) {
            return ClickEventsDegradationLevel.NORMAL;
        }

        double fillRatio = computeFillRatio(queueSize, queueCapacity);
        ClickEventsDegradationLevel level = this.autoLevel;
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
                if (autoLevel != ClickEventsDegradationLevel.SHEDDING) {
                    transitionAutoLocked(
                            ClickEventsDegradationLevel.NORMAL,
                            ClickEventsDegradationLevel.SHEDDING,
                            REASON_DISPATCH_FAILURE,
                            fillRatio,
                            now
                    );
                } else {
                    lastTransitionMillis = now;
                    log.warn(
                            "Click events overload guard remains in SHEDDING: reason={}, consecutiveFailures={}, failureCooldownMs={}",
                            REASON_DISPATCH_FAILURE,
                            consecutiveFailures,
                            failureCooldownMillis
                    );
                }
            }
        }
    }

    public void setManualOverride(ClickEventsDegradationLevel level) {
        if (level == null) {
            clearManualOverride();
            return;
        }
        synchronized (stateLock) {
            ClickEventsDegradationLevel previousEffective = this.currentLevel;
            this.manualOverride = level;
            this.currentLevel = level;
            if (previousEffective != level) {
                this.lastTransitionMillis = clock.millis();
                recordTransitionMetric(previousEffective, level, REASON_MANUAL_OVERRIDE);
                log.info("Click events manual degradation override set: from={}, to={}", previousEffective, level);
            }
        }
    }

    public void clearManualOverride() {
        synchronized (stateLock) {
            ClickEventsDegradationLevel previousEffective = this.currentLevel;
            this.manualOverride = null;
            ClickEventsDegradationLevel nextEffective = properties.enabled()
                    ? this.autoLevel
                    : ClickEventsDegradationLevel.NORMAL;
            this.currentLevel = nextEffective;
            if (previousEffective != nextEffective) {
                this.lastTransitionMillis = clock.millis();
                recordTransitionMetric(previousEffective, nextEffective, REASON_MANUAL_OVERRIDE);
                log.info("Click events manual degradation override cleared: from={}, to={}", previousEffective, nextEffective);
            }
        }
    }

    public ClickEventsDegradationLevel currentLevel() {
        return currentLevel;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    private boolean needsEvaluationUnderLock(ClickEventsDegradationLevel level, double fillRatio) {
        if (level == ClickEventsDegradationLevel.NORMAL) {
            return fillRatio >= properties.shedEnterRatio();
        }
        long openUntil = this.failureCircuitOpenUntilMillis;
        if (openUntil > 0L) {
            return clock.millis() >= openUntil;
        }
        return fillRatio <= properties.shedExitRatio()
                && clock.millis() - this.lastTransitionMillis >= recoveryCooldownMillis;
    }

    private ClickEventsDegradationLevel evaluateLocked(double fillRatio, long now) {
        if (fillRatio >= properties.shedEnterRatio()) {
            if (autoLevel != ClickEventsDegradationLevel.SHEDDING) {
                transitionAutoLocked(
                        ClickEventsDegradationLevel.NORMAL,
                        ClickEventsDegradationLevel.SHEDDING,
                        REASON_QUEUE_HIGH_WATERMARK,
                        fillRatio,
                        now
                );
            }
            return this.autoLevel;
        }

        if (autoLevel != ClickEventsDegradationLevel.SHEDDING) {
            return this.autoLevel;
        }

        if (failureCircuitOpenUntilMillis > 0L) {
            if (now < failureCircuitOpenUntilMillis) {
                return this.autoLevel;
            }
            failureCircuitOpenUntilMillis = 0L;
            transitionAutoLocked(
                    ClickEventsDegradationLevel.SHEDDING,
                    ClickEventsDegradationLevel.NORMAL,
                    REASON_FAILURE_COOLDOWN,
                    fillRatio,
                    now
            );
            return this.autoLevel;
        }

        if (fillRatio <= properties.shedExitRatio() && now - lastTransitionMillis >= recoveryCooldownMillis) {
            transitionAutoLocked(
                    ClickEventsDegradationLevel.SHEDDING,
                    ClickEventsDegradationLevel.NORMAL,
                    REASON_QUEUE_RECOVERED,
                    fillRatio,
                    now
            );
        }
        return this.autoLevel;
    }

    private void transitionAutoLocked(
            ClickEventsDegradationLevel from,
            ClickEventsDegradationLevel to,
            String reason,
            double fillRatio,
            long now
    ) {
        this.autoLevel = to;
        this.currentLevel = to;
        this.lastTransitionMillis = now;
        recordTransitionMetric(from, to, reason);
        if (to == ClickEventsDegradationLevel.SHEDDING) {
            log.warn(
                    "Click events entering SHEDDING overload guard: from={}, to={}, reason={}, fillRatio={}, consecutiveFailures={}",
                    from,
                    to,
                    reason,
                    String.format(Locale.ROOT, "%.3f", fillRatio),
                    consecutiveFailures
            );
        } else {
            log.info(
                    "Click events exiting SHEDDING overload guard: from={}, to={}, reason={}, fillRatio={}",
                    from,
                    to,
                    reason,
                    String.format(Locale.ROOT, "%.3f", fillRatio)
            );
        }
    }

    private void preRegisterTransition(ClickEventsDegradationLevel from, ClickEventsDegradationLevel to, String reason) {
        transitionCounters.computeIfAbsent(new TransitionKey(from, to, reason), this::registerTransitionCounter);
    }

    private void recordTransitionMetric(ClickEventsDegradationLevel from, ClickEventsDegradationLevel to, String reason) {
        transitionCounters.computeIfAbsent(new TransitionKey(from, to, reason), this::registerTransitionCounter).increment();
    }

    private Counter registerTransitionCounter(TransitionKey key) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of click events overload guard state transitions")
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

    private record TransitionKey(ClickEventsDegradationLevel from, ClickEventsDegradationLevel to, String reason) {
    }
}
