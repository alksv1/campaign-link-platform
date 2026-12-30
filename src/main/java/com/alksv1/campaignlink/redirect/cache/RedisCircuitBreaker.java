package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * 跳转链路共享的零依赖三态 Redis 熔断器（{@link State#CLOSED} / {@link State#OPEN} / {@link State#HALF_OPEN}）。
 * <p>
 * 核心并发与稳定性设计：
 * <ol>
 *   <li><b>健康态零锁快路径</b>：使用 {@code volatile State state} 维护当前状态，稳态 {@link State#CLOSED} 下
 *       {@link #tryAcquirePermission()} 直接无锁放行，且 {@link #onSuccess()} 在连续失败计数已为 0 时跳过加锁与写操作，
 *       避免高并发跳转热路径产生锁竞争与缓存行抖动；</li>
 *   <li><b>连续失败触发熔断</b>：在 {@link State#CLOSED} 下仅当发生真实 Redis 连接/命令异常时累加连续失败次数，
 *       任一正常 Redis 响应都会将连续失败计数清零；达到 {@code failureThreshold} 后打开熔断器，后续调用在
 *       {@code openDuration} 内以 ~0ms 直接短路返回 {@code false}（调用方按各组件语义 fail-open 降级）；</li>
 *   <li><b>半开有界探测防惊群</b>：熔断窗口到期后仅允许进入 {@link State#HALF_OPEN} 并放行最多
 *       {@code halfOpenMaxProbes} 个并发探测请求（按 {@code inFlightProbes + halfOpenSuccesses < halfOpenMaxProbes}
 *       严格限流），其余请求继续短路避免瞬间打爆刚恢复的 Redis；全部探测成功即恢复 {@link State#CLOSED}，
 *       任一探测失败立即重新回到 {@link State#OPEN} 并刷新熔断计时起点；</li>
 *   <li><b>单调时钟防回拨</b>：基于 {@link System#nanoTime()} 差值（{@code nowNanos - openedAtNanos}）计算熔断时长，
 *       不受系统挂钟（NTP/闰秒）回拨影响，并支持单测注入确定性时钟实现零 {@code Thread.sleep} 验证。</li>
 * </ol>
 */
@Component
public class RedisCircuitBreaker {

    public static final String STATE_METRIC = "campaignlink.cache.redis.circuit_breaker.state";
    public static final String CALLS_METRIC = "campaignlink.cache.redis.circuit_breaker.calls";
    public static final String TRANSITIONS_METRIC = "campaignlink.cache.redis.circuit_breaker.transitions";
    public static final String OUTCOME_TAG = "outcome";
    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";

    private static final Logger log = LoggerFactory.getLogger(RedisCircuitBreaker.class);

    private final RedisCircuitBreakerProperties properties;
    private final LongSupplier nanoTimeSupplier;
    private final long openDurationNanos;
    private final Object stateLock = new Object();

    private volatile State state = State.CLOSED;
    private volatile int consecutiveFailures = 0;
    private long openedAtNanos = 0L;
    private int inFlightProbes = 0;
    private int halfOpenSuccesses = 0;

    private final Counter callsPermittedCounter;
    private final Counter callsProbePermittedCounter;
    private final Counter callsShortCircuitedCounter;
    private final Counter callsBypassCounter;

    private final Counter closedToOpenCounter;
    private final Counter openToHalfOpenCounter;
    private final Counter halfOpenToClosedCounter;
    private final Counter halfOpenToOpenCounter;

    @Autowired
    public RedisCircuitBreaker(RedisCircuitBreakerProperties properties, MeterRegistry meterRegistry) {
        this(properties, meterRegistry, System::nanoTime);
    }

    public RedisCircuitBreaker(
            RedisCircuitBreakerProperties properties,
            MeterRegistry meterRegistry,
            LongSupplier nanoTimeSupplier
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier must not be null");
        this.openDurationNanos = properties.openDuration().toNanos();

        Gauge.builder(STATE_METRIC, this, breaker -> breaker.state().metricValue())
                .description("Current state of the Redis circuit breaker (0=CLOSED, 1=HALF_OPEN, 2=OPEN)")
                .register(meterRegistry);

        this.callsPermittedCounter = registerCallsCounter(meterRegistry, "permitted");
        this.callsProbePermittedCounter = registerCallsCounter(meterRegistry, "probe_permitted");
        this.callsShortCircuitedCounter = registerCallsCounter(meterRegistry, "short_circuited");
        this.callsBypassCounter = registerCallsCounter(meterRegistry, "bypass");

        this.closedToOpenCounter = registerTransitionCounter(meterRegistry, "closed", "open");
        this.openToHalfOpenCounter = registerTransitionCounter(meterRegistry, "open", "half_open");
        this.halfOpenToClosedCounter = registerTransitionCounter(meterRegistry, "half_open", "closed");
        this.halfOpenToOpenCounter = registerTransitionCounter(meterRegistry, "half_open", "open");
    }

    /**
     * 尝试申请一次 Redis 调用许可。
     *
     * @return {@code true} 表示允许访问 Redis（正常放行、开关旁路或半开探测放行）；
     *         {@code false} 表示熔断器已打开或半开探测名额已满，调用方应立即短路降级
     */
    public boolean tryAcquirePermission() {
        if (!properties.enabled()) {
            callsBypassCounter.increment();
            return true;
        }
        // 稳态 CLOSED 走无锁快路径，直接放行避免高并发锁竞争
        if (state == State.CLOSED) {
            callsPermittedCounter.increment();
            return true;
        }

        synchronized (stateLock) {
            if (state == State.CLOSED) {
                callsPermittedCounter.increment();
                return true;
            }
            if (state == State.OPEN) {
                long nowNanos = nanoTimeSupplier.getAsLong();
                if (nowNanos - openedAtNanos < openDurationNanos) {
                    callsShortCircuitedCounter.increment();
                    return false;
                }
                state = State.HALF_OPEN;
                inFlightProbes = 1;
                halfOpenSuccesses = 0;
                openToHalfOpenCounter.increment();
                callsProbePermittedCounter.increment();
                log.info(
                        "Redis 熔断器进入半开探测状态: openDurationMs={}, halfOpenMaxProbes={}",
                        properties.openDuration().toMillis(),
                        properties.halfOpenMaxProbes()
                );
                return true;
            }

            // HALF_OPEN：严格限制在途探测数 + 已成功探测数之和不超过 halfOpenMaxProbes，防止恢复期并发惊群
            if (inFlightProbes + halfOpenSuccesses < properties.halfOpenMaxProbes()) {
                inFlightProbes++;
                callsProbePermittedCounter.increment();
                return true;
            }
            callsShortCircuitedCounter.increment();
            return false;
        }
    }

    /**
     * 记录一次真实 Redis 命令执行成功（包括缓存未命中、锁竞争、布隆位为 0 等合法 Redis 响应）。
     */
    public void onSuccess() {
        if (!properties.enabled()) {
            return;
        }
        if (state == State.CLOSED) {
            // 绝大多数健康调用 consecutiveFailures 已为 0，直接跳过加锁与写操作实现零竞争
            if (consecutiveFailures != 0) {
                synchronized (stateLock) {
                    if (state == State.CLOSED) {
                        consecutiveFailures = 0;
                    }
                }
            }
            return;
        }

        synchronized (stateLock) {
            if (state == State.CLOSED) {
                if (consecutiveFailures != 0) {
                    consecutiveFailures = 0;
                }
                return;
            }
            if (state == State.HALF_OPEN) {
                if (inFlightProbes > 0) {
                    inFlightProbes--;
                }
                halfOpenSuccesses++;
                if (halfOpenSuccesses >= properties.halfOpenMaxProbes()) {
                    state = State.CLOSED;
                    consecutiveFailures = 0;
                    inFlightProbes = 0;
                    halfOpenSuccesses = 0;
                    halfOpenToClosedCounter.increment();
                    log.info(
                            "Redis 熔断器半开探测全部成功，已恢复闭合状态: probesSucceeded={}",
                            properties.halfOpenMaxProbes()
                    );
                }
            }
        }
    }

    /**
     * 记录一次 Redis 命令/连接异常失败。
     * <p>
     * 仅应由底层 Redis 调用异常触发；业务层 JSON 反序列化失败、锁竞争等非 Redis 故障不得调用本方法。
     */
    public void onFailure() {
        if (!properties.enabled()) {
            return;
        }

        synchronized (stateLock) {
            if (state == State.CLOSED) {
                consecutiveFailures++;
                if (consecutiveFailures >= properties.failureThreshold()) {
                    state = State.OPEN;
                    openedAtNanos = nanoTimeSupplier.getAsLong();
                    inFlightProbes = 0;
                    halfOpenSuccesses = 0;
                    closedToOpenCounter.increment();
                    log.warn(
                            "Redis 熔断器触发打开，后续请求将在熔断窗口内短路降级: consecutiveFailures={}, threshold={}, openDurationMs={}",
                            consecutiveFailures,
                            properties.failureThreshold(),
                            properties.openDuration().toMillis()
                    );
                }
            } else if (state == State.HALF_OPEN) {
                if (inFlightProbes > 0) {
                    inFlightProbes--;
                }
                state = State.OPEN;
                openedAtNanos = nanoTimeSupplier.getAsLong();
                consecutiveFailures = 0;
                inFlightProbes = 0;
                halfOpenSuccesses = 0;
                halfOpenToOpenCounter.increment();
                log.warn(
                        "Redis 熔断器半开探测失败，重新进入打开状态: openDurationMs={}",
                        properties.openDuration().toMillis()
                );
            }
        }
    }

    public State state() {
        return state;
    }

    /**
     * 只读判断熔断器当前是否仍处于有效打开（短路）窗口内，不消耗半开探测名额也不触发状态转换。
     * <p>
     * 当开关关闭、处于 {@link State#CLOSED}/{@link State#HALF_OPEN}，或虽处于 {@link State#OPEN} 但
     * {@code openDuration} 冷却窗口已到期（已具备进入半开探测的条件）时均返回 {@code false}，
     * 使得 L1 后台异步刷新等调用方在故障期直接跳过回源保护 MySQL，并在冷却窗口到期后能够自然触发恢复探测。
     */
    public boolean isOpen() {
        if (!properties.enabled() || state != State.OPEN) {
            return false;
        }
        synchronized (stateLock) {
            return state == State.OPEN && (nanoTimeSupplier.getAsLong() - openedAtNanos < openDurationNanos);
        }
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    private static Counter registerCallsCounter(MeterRegistry meterRegistry, String outcome) {
        return Counter.builder(CALLS_METRIC)
                .description("Number of Redis circuit breaker permission checks grouped by outcome")
                .tag(OUTCOME_TAG, outcome)
                .register(meterRegistry);
    }

    private static Counter registerTransitionCounter(MeterRegistry meterRegistry, String from, String to) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of Redis circuit breaker state transitions")
                .tag(FROM_TAG, from)
                .tag(TO_TAG, to)
                .register(meterRegistry);
    }

    public enum State {
        CLOSED(0),
        HALF_OPEN(1),
        OPEN(2);

        private final int metricValue;

        State(int metricValue) {
            this.metricValue = metricValue;
        }

        public int metricValue() {
            return metricValue;
        }
    }
}
