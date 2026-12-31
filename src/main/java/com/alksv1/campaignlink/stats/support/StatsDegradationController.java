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
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 异步点击统计三级降级状态机与背压自保护控制器。
 *
 * <p>核心并发与稳定性设计：
 * <ol>
 *   <li><b>热路径零锁快读</b>：正常稳态 {@link StatsDegradationLevel#LEVEL_0} 或启用手动覆盖时仅读取 {@code volatile} 字段，
 *       仅在触发升级阈值、故障冷却到期或满足滞回恢复条件时才进入 {@code stateLock} 执行二次校验与状态迁移；</li>
 *   <li><b>立即升级 + 滞回防抖恢复</b>：队列水位触及 {@code level1EnterRatio} / {@code level2EnterRatio} 时立即升级，
 *       恢复则必须同时满足滞回退出阈值（{@code level2ExitRatio} / {@code level1ExitRatio}）与 {@code recoveryCooldown}
 *       最小驻留时间，且严格逐级回退（{@code LEVEL_2 -> LEVEL_1 -> LEVEL_0}）；</li>
 *   <li><b>下游分发连续失败熔断与半开探测</b>：连续分发异常达到 {@code consecutiveFailuresToLevel2} 后立即切入
 *       {@link StatsDegradationLevel#LEVEL_2} 并维持至少 {@code failureCooldown}；冷却到期后先降至
 *       {@link StatsDegradationLevel#LEVEL_1} 探测下游恢复情况，探测成功清零连续失败后才允许恢复至
 *       {@link StatsDegradationLevel#LEVEL_0}，探测再失败则立即重开 {@link StatsDegradationLevel#LEVEL_2}。</li>
 * </ol></p>
 */
@Component
public class StatsDegradationController {

    public static final String LEVEL_METRIC = "campaignlink.stats.degradation.level";
    public static final String TRANSITIONS_METRIC = "campaignlink.stats.degradation.transitions";
    public static final String LEVEL1_EVENTS_METRIC = "campaignlink.stats.degradation.level1.events";

    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";
    public static final String REASON_TAG = "reason";
    public static final String CHANNEL_MODE_TAG = "channel_mode";

    public static final String REASON_QUEUE_HIGH_WATERMARK = "queue_high_watermark";
    public static final String REASON_QUEUE_RECOVERED = "queue_recovered";
    public static final String REASON_DISPATCH_FAILURE = "dispatch_failure";
    public static final String REASON_FAILURE_COOLDOWN = "failure_cooldown";
    public static final String REASON_MANUAL_OVERRIDE = "manual_override";

    public static final String CHANNEL_MODE_SAMPLED = "sampled";
    public static final String CHANNEL_MODE_UNSAMPLED = "unsampled";

    private static final Logger log = LoggerFactory.getLogger(StatsDegradationController.class);

    private final StatsDegradationProperties properties;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final long failureCooldownMillis;
    private final long recoveryCooldownMillis;
    private final Object stateLock = new Object();

    private final ConcurrentMap<TransitionKey, Counter> transitionCounters = new ConcurrentHashMap<>();
    private final Counter level1SampledCounter;
    private final Counter level1UnsampledCounter;

    private volatile StatsDegradationLevel autoLevel = StatsDegradationLevel.LEVEL_0;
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
        this.currentLevel = this.manualOverride != null
                ? this.manualOverride
                : StatsDegradationLevel.LEVEL_0;
        this.lastTransitionMillis = clock.millis();

        Gauge.builder(LEVEL_METRIC, this, controller -> controller.currentLevel().code())
                .description("Current click stats degradation level (0=LEVEL_0, 1=LEVEL_1, 2=LEVEL_2)")
                .register(meterRegistry);

        // 构造期预注册主要自动降级/恢复转移指标，确保 /actuator/metrics 立即可见
        preRegisterTransition(StatsDegradationLevel.LEVEL_0, StatsDegradationLevel.LEVEL_1, REASON_QUEUE_HIGH_WATERMARK);
        preRegisterTransition(StatsDegradationLevel.LEVEL_0, StatsDegradationLevel.LEVEL_2, REASON_QUEUE_HIGH_WATERMARK);
        preRegisterTransition(StatsDegradationLevel.LEVEL_1, StatsDegradationLevel.LEVEL_2, REASON_QUEUE_HIGH_WATERMARK);
        preRegisterTransition(StatsDegradationLevel.LEVEL_2, StatsDegradationLevel.LEVEL_1, REASON_QUEUE_RECOVERED);
        preRegisterTransition(StatsDegradationLevel.LEVEL_1, StatsDegradationLevel.LEVEL_0, REASON_QUEUE_RECOVERED);
        preRegisterTransition(StatsDegradationLevel.LEVEL_0, StatsDegradationLevel.LEVEL_2, REASON_DISPATCH_FAILURE);
        preRegisterTransition(StatsDegradationLevel.LEVEL_1, StatsDegradationLevel.LEVEL_2, REASON_DISPATCH_FAILURE);
        preRegisterTransition(StatsDegradationLevel.LEVEL_2, StatsDegradationLevel.LEVEL_1, REASON_FAILURE_COOLDOWN);

        this.level1SampledCounter = registerLevel1EventsCounter(meterRegistry, CHANNEL_MODE_SAMPLED);
        this.level1UnsampledCounter = registerLevel1EventsCounter(meterRegistry, CHANNEL_MODE_UNSAMPLED);
    }

    /**
     * 基于当前队列占用情况评估并返回生效的降级级别（热路径无锁）。
     */
    public StatsDegradationLevel evaluate(int queueSize, int queueCapacity) {
        StatsDegradationLevel override = this.manualOverride;
        if (override != null) {
            return override;
        }
        if (!properties.enabled()) {
            return StatsDegradationLevel.LEVEL_0;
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

    /**
     * 批次分发成功回调：清零连续失败计数与故障冷却窗口，并按滞回与冷却规则尝试恢复。
     */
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

    /**
     * 批次分发失败回调：累加连续失败次数；达到阈值后立即进入（或延长）故障保护 {@link StatsDegradationLevel#LEVEL_2}。
     */
    public void recordDispatchFailure(int queueSize, int queueCapacity) {
        if (!properties.enabled()) {
            return;
        }
        synchronized (stateLock) {
            if (manualOverride != null) {
                return;
            }
            consecutiveFailures++;
            if (consecutiveFailures >= properties.consecutiveFailuresToLevel2()) {
                long now = clock.millis();
                double fillRatio = computeFillRatio(queueSize, queueCapacity);
                failureCircuitOpenUntilMillis = now + failureCooldownMillis;
                StatsDegradationLevel previous = autoLevel;
                if (previous != StatsDegradationLevel.LEVEL_2) {
                    transitionAutoLocked(previous, StatsDegradationLevel.LEVEL_2, REASON_DISPATCH_FAILURE, fillRatio, now);
                } else {
                    lastTransitionMillis = now;
                    log.warn(
                            "统计链路自动降级延续故障保护: level={}, reason={}, consecutiveFailures={}, failureCooldownMs={}",
                            StatsDegradationLevel.LEVEL_2,
                            REASON_DISPATCH_FAILURE,
                            consecutiveFailures,
                            failureCooldownMillis
                    );
                }
            }
        }
    }

    /**
     * 设置手动降级覆盖级别（传入 {@code null} 等价于 {@link #clearManualOverride()}）。
     */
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
                log.info(
                        "统计链路手动降级覆盖生效: from={}, to={}, manualOverride={}",
                        previousEffective,
                        level,
                        level
                );
            }
        }
    }

    /**
     * 清除手动降级覆盖，恢复自动评估（或当 {@code enabled=false} 时恢复为 {@link StatsDegradationLevel#LEVEL_0}）。
     */
    public void clearManualOverride() {
        synchronized (stateLock) {
            StatsDegradationLevel previousEffective = this.currentLevel;
            this.manualOverride = null;
            StatsDegradationLevel nextEffective = properties.enabled()
                    ? this.autoLevel
                    : StatsDegradationLevel.LEVEL_0;
            this.currentLevel = nextEffective;
            if (previousEffective != nextEffective) {
                this.lastTransitionMillis = clock.millis();
                recordTransitionMetric(previousEffective, nextEffective, REASON_MANUAL_OVERRIDE);
                log.info(
                        "统计链路手动降级覆盖已清除: from={}, to={}",
                        previousEffective,
                        nextEffective
                );
            }
        }
    }

    /**
     * 记录一条在 Level 1 轻量化降级模式下聚合的事件采样归类。
     */
    public void recordLevel1Event(boolean sampled) {
        if (sampled) {
            level1SampledCounter.increment();
        } else {
            level1UnsampledCounter.increment();
        }
    }

    public StatsDegradationLevel currentLevel() {
        return currentLevel;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    public double level1ChannelSampleRate() {
        return properties.level1ChannelSampleRate();
    }

    private boolean needsEvaluationUnderLock(StatsDegradationLevel level, double fillRatio) {
        if (fillRatio >= properties.level2EnterRatio() && level != StatsDegradationLevel.LEVEL_2) {
            return true;
        }
        if (fillRatio >= properties.level1EnterRatio() && level == StatsDegradationLevel.LEVEL_0) {
            return true;
        }
        if (level == StatsDegradationLevel.LEVEL_0) {
            return false;
        }
        long openUntil = this.failureCircuitOpenUntilMillis;
        if (level == StatsDegradationLevel.LEVEL_2 && openUntil > 0L) {
            return clock.millis() >= openUntil;
        }
        if (level == StatsDegradationLevel.LEVEL_2 && fillRatio <= properties.level2ExitRatio()) {
            return clock.millis() - this.lastTransitionMillis >= recoveryCooldownMillis;
        }
        if (level == StatsDegradationLevel.LEVEL_1
                && fillRatio <= properties.level1ExitRatio()
                && this.consecutiveFailures == 0) {
            return clock.millis() - this.lastTransitionMillis >= recoveryCooldownMillis;
        }
        return false;
    }

    private StatsDegradationLevel evaluateLocked(double fillRatio, long now) {
        StatsDegradationLevel level = this.autoLevel;

        // 1. 立即升级（无冷却时间）
        if (fillRatio >= properties.level2EnterRatio() && level != StatsDegradationLevel.LEVEL_2) {
            transitionAutoLocked(level, StatsDegradationLevel.LEVEL_2, REASON_QUEUE_HIGH_WATERMARK, fillRatio, now);
            return this.autoLevel;
        }
        if (fillRatio >= properties.level1EnterRatio() && level == StatsDegradationLevel.LEVEL_0) {
            transitionAutoLocked(level, StatsDegradationLevel.LEVEL_1, REASON_QUEUE_HIGH_WATERMARK, fillRatio, now);
            return this.autoLevel;
        }

        // 2. 故障熔断冷却恢复（冷却未满保持 LEVEL_2；冷却到期且队列低于 L2 阈值则步降至 LEVEL_1 探测）
        if (level == StatsDegradationLevel.LEVEL_2 && failureCircuitOpenUntilMillis > 0L) {
            if (now < failureCircuitOpenUntilMillis) {
                return level;
            }
            failureCircuitOpenUntilMillis = 0L;
            if (fillRatio < properties.level2EnterRatio()) {
                transitionAutoLocked(
                        StatsDegradationLevel.LEVEL_2,
                        StatsDegradationLevel.LEVEL_1,
                        REASON_FAILURE_COOLDOWN,
                        fillRatio,
                        now
                );
            }
            return this.autoLevel;
        }

        // 3. 队列水位滞回恢复（受 recoveryCooldown 约束，严格逐级回退）
        if (failureCircuitOpenUntilMillis == 0L && now - lastTransitionMillis >= recoveryCooldownMillis) {
            if (level == StatsDegradationLevel.LEVEL_2 && fillRatio <= properties.level2ExitRatio()) {
                transitionAutoLocked(
                        StatsDegradationLevel.LEVEL_2,
                        StatsDegradationLevel.LEVEL_1,
                        REASON_QUEUE_RECOVERED,
                        fillRatio,
                        now
                );
            } else if (level == StatsDegradationLevel.LEVEL_1
                    && fillRatio <= properties.level1ExitRatio()
                    && consecutiveFailures == 0) {
                transitionAutoLocked(
                        StatsDegradationLevel.LEVEL_1,
                        StatsDegradationLevel.LEVEL_0,
                        REASON_QUEUE_RECOVERED,
                        fillRatio,
                        now
                );
            }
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
        if (to.code() > from.code()) {
            log.warn(
                    "统计链路自动降级: from={}, to={}, reason={}, fillRatio={}, consecutiveFailures={}",
                    from,
                    to,
                    reason,
                    String.format(java.util.Locale.ROOT, "%.3f", fillRatio),
                    consecutiveFailures
            );
        } else {
            log.info(
                    "统计链路降级恢复: from={}, to={}, reason={}, fillRatio={}",
                    from,
                    to,
                    reason,
                    String.format(java.util.Locale.ROOT, "%.3f", fillRatio)
            );
        }
    }

    private void preRegisterTransition(StatsDegradationLevel from, StatsDegradationLevel to, String reason) {
        TransitionKey key = new TransitionKey(from, to, reason);
        transitionCounters.computeIfAbsent(key, this::registerTransitionCounter);
    }

    private void recordTransitionMetric(StatsDegradationLevel from, StatsDegradationLevel to, String reason) {
        TransitionKey key = new TransitionKey(from, to, reason);
        transitionCounters.computeIfAbsent(key, this::registerTransitionCounter).increment();
    }

    private Counter registerTransitionCounter(TransitionKey key) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of click stats degradation level transitions")
                .tag(FROM_TAG, key.from().tagValue())
                .tag(TO_TAG, key.to().tagValue())
                .tag(REASON_TAG, key.reason())
                .register(meterRegistry);
    }

    private static Counter registerLevel1EventsCounter(MeterRegistry meterRegistry, String channelMode) {
        return Counter.builder(LEVEL1_EVENTS_METRIC)
                .description("Number of click events aggregated in Level 1 degraded mode grouped by channel sampling mode")
                .tag(CHANNEL_MODE_TAG, channelMode)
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
