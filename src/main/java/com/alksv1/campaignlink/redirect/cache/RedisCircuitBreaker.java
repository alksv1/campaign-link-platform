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
 *   <li><b>健康态零锁快路径与原子状态代次快照</b>：使用不可变 {@code volatile StateSnapshot(state, generation)}
 *       原子发布当前状态与单调递增代次，稳态 {@link State#CLOSED} 下 {@link #tryAcquirePermission()} 无锁原子读取
 *       {@code (state, generation)} 避免撕裂读；{@link #onSuccess(Permission)} 在同代次 {@link State#CLOSED}
 *       且连续失败计数为 0 时跳过加锁与写操作，避免高并发跳转热路径产生锁竞争与缓存行抖动；</li>
 *   <li><b>代次隔离防跨态迟到回调污染</b>：每次状态转换均在 {@code stateLock} 下递增 {@code generation}，
 *       {@link #tryAcquirePermission()} 返回携带代次与探测角色标记的 {@link Permission} 令牌；
 *       若 {@link State#CLOSED} 期在途请求在熔断器经历 {@code CLOSED -> OPEN -> HALF_OPEN} 后才迟到返回，
 *       其旧代次回调会被直接忽略，不会误扣当前 {@link State#HALF_OPEN} 的 {@code inFlightProbes}、
 *       也不会在真实探测完成前提前闭合或误触发重开；</li>
 *   <li><b>连续失败触发熔断</b>：在 {@link State#CLOSED} 下仅当发生真实 Redis 连接/命令异常时累加连续失败次数，
 *       任一正常 Redis 响应都会将连续失败计数清零；达到 {@code failureThreshold} 后打开熔断器，后续调用在
 *       {@code openDuration} 内以 ~0ms 直接短路返回 {@link Permission#DENIED}（调用方按各组件语义 fail-open 降级）；</li>
 *   <li><b>半开有界探测防惊群</b>：熔断窗口到期后仅允许进入 {@link State#HALF_OPEN} 并放行最多
 *       {@code halfOpenMaxProbes} 个并发探测请求（按 {@code inFlightProbes + halfOpenSuccesses < halfOpenMaxProbes}
 *       严格限流），其余请求继续短路避免瞬间打爆刚恢复的 Redis；仅同代次探测令牌的成功/失败回调可推进探测计数，
 *       全部探测成功即恢复 {@link State#CLOSED}，任一探测失败立即重新回到 {@link State#OPEN} 并刷新熔断计时起点；</li>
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

    private volatile StateSnapshot snapshot = new StateSnapshot(State.CLOSED, 0L);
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
     * 尝试申请一次 Redis 调用许可，并返回绑定当前状态代次与探测角色的 {@link Permission} 令牌。
     * <p>
     * 调用方应在获得 {@code permission.permitted() == true} 后执行 Redis 命令，并将同一令牌原样传回
     * {@link #onSuccess(Permission)} 或 {@link #onFailure(Permission)}，从而防止跨状态代次的迟到回调污染熔断状态机。
     *
     * @return 调用许可令牌（{@link Permission#permitted()} 为 {@code false} 表示熔断短路，调用方应立即降级）
     */
    public Permission tryAcquirePermission() {
        if (!properties.enabled()) {
            callsBypassCounter.increment();
            return Permission.BYPASS;
        }
        // 稳态 CLOSED 走无锁快路径：单次 volatile 读获取原子 (state, generation) 快照，避免撕裂读与锁竞争
        StateSnapshot current = snapshot;
        if (current.state() == State.CLOSED) {
            callsPermittedCounter.increment();
            return Permission.closed(current.generation());
        }

        synchronized (stateLock) {
            current = snapshot;
            if (current.state() == State.CLOSED) {
                callsPermittedCounter.increment();
                return Permission.closed(current.generation());
            }
            if (current.state() == State.OPEN) {
                long nowNanos = nanoTimeSupplier.getAsLong();
                if (nowNanos - openedAtNanos < openDurationNanos) {
                    callsShortCircuitedCounter.increment();
                    return Permission.DENIED;
                }
                long nextGeneration = current.generation() + 1L;
                snapshot = new StateSnapshot(State.HALF_OPEN, nextGeneration);
                inFlightProbes = 1;
                halfOpenSuccesses = 0;
                openToHalfOpenCounter.increment();
                callsProbePermittedCounter.increment();
                log.info(
                        "Redis 熔断器进入半开探测状态: openDurationMs={}, halfOpenMaxProbes={}",
                        properties.openDuration().toMillis(),
                        properties.halfOpenMaxProbes()
                );
                return Permission.probe(nextGeneration);
            }

            // HALF_OPEN：严格限制在途探测数 + 已成功探测数之和不超过 halfOpenMaxProbes，防止恢复期并发惊群
            if (inFlightProbes + halfOpenSuccesses < properties.halfOpenMaxProbes()) {
                inFlightProbes++;
                callsProbePermittedCounter.increment();
                return Permission.probe(current.generation());
            }
            callsShortCircuitedCounter.increment();
            return Permission.DENIED;
        }
    }

    /**
     * 记录一次真实 Redis 命令执行成功（包括缓存未命中、锁竞争、布隆位为 0 等合法 Redis 响应）。
     * <p>
     * 仅当令牌有效且与当前状态代次匹配时才生效；过期的旧代次回调（如熔断前发起的 {@link State#CLOSED} 调用在
     * {@link State#HALF_OPEN} 期间迟到完成）会被静默忽略，避免误扣半开探测配额或提前闭合熔断器。
     */
    public void onSuccess(Permission permission) {
        if (!properties.enabled() || permission == null || !permission.permitted() || permission.bypass()) {
            return;
        }
        StateSnapshot current = snapshot;
        if (!permission.probe()
                && current.state() == State.CLOSED
                && current.generation() == permission.generation()) {
            // 绝大多数健康调用 consecutiveFailures 已为 0，直接跳过加锁与写操作实现零竞争
            if (consecutiveFailures != 0) {
                synchronized (stateLock) {
                    StateSnapshot locked = snapshot;
                    if (locked.state() == State.CLOSED && locked.generation() == permission.generation()) {
                        consecutiveFailures = 0;
                    }
                }
            }
            return;
        }

        synchronized (stateLock) {
            StateSnapshot locked = snapshot;
            // 代次不匹配说明熔断器已发生状态迁移，直接忽略迟到/过期回调，严禁污染当前代次的探测或失败计数
            if (locked.generation() != permission.generation()) {
                return;
            }
            if (locked.state() == State.CLOSED) {
                if (!permission.probe() && consecutiveFailures != 0) {
                    consecutiveFailures = 0;
                }
                return;
            }
            if (locked.state() == State.HALF_OPEN && permission.probe()) {
                inFlightProbes = Math.max(0, inFlightProbes - 1);
                halfOpenSuccesses++;
                if (halfOpenSuccesses >= properties.halfOpenMaxProbes()) {
                    snapshot = new StateSnapshot(State.CLOSED, locked.generation() + 1L);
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
     * 代次不匹配或探测角色不匹配的迟到失败回调会被静默忽略，避免误伤当前代次的半开探测或重复触发打开。
     */
    public void onFailure(Permission permission) {
        if (!properties.enabled() || permission == null || !permission.permitted() || permission.bypass()) {
            return;
        }

        synchronized (stateLock) {
            StateSnapshot locked = snapshot;
            // 代次不匹配说明该失败归属历史状态代次，直接丢弃，防止旧 CLOSED 失败中断新一轮 HALF_OPEN 探测
            if (locked.generation() != permission.generation()) {
                return;
            }
            if (locked.state() == State.CLOSED && !permission.probe()) {
                consecutiveFailures++;
                if (consecutiveFailures >= properties.failureThreshold()) {
                    int failures = consecutiveFailures;
                    snapshot = new StateSnapshot(State.OPEN, locked.generation() + 1L);
                    openedAtNanos = nanoTimeSupplier.getAsLong();
                    consecutiveFailures = 0;
                    inFlightProbes = 0;
                    halfOpenSuccesses = 0;
                    closedToOpenCounter.increment();
                    log.warn(
                            "Redis 熔断器触发打开，后续请求将在熔断窗口内短路降级: consecutiveFailures={}, threshold={}, openDurationMs={}",
                            failures,
                            properties.failureThreshold(),
                            properties.openDuration().toMillis()
                    );
                }
            } else if (locked.state() == State.HALF_OPEN && permission.probe()) {
                snapshot = new StateSnapshot(State.OPEN, locked.generation() + 1L);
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
        return snapshot.state();
    }

    /**
     * 只读判断熔断器当前是否仍处于有效打开（短路）窗口内，不消耗半开探测名额也不触发状态转换。
     * <p>
     * 当开关关闭、处于 {@link State#CLOSED}/{@link State#HALF_OPEN}，或虽处于 {@link State#OPEN} 但
     * {@code openDuration} 冷却窗口已到期（已具备进入半开探测的条件）时均返回 {@code false}，
     * 使得 L1 后台异步刷新等调用方在故障期直接跳过回源保护 MySQL，并在冷却窗口到期后能够自然触发恢复探测。
     */
    public boolean isOpen() {
        if (!properties.enabled() || snapshot.state() != State.OPEN) {
            return false;
        }
        synchronized (stateLock) {
            return snapshot.state() == State.OPEN
                    && (nanoTimeSupplier.getAsLong() - openedAtNanos < openDurationNanos);
        }
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    long currentGeneration() {
        return snapshot.generation();
    }

    int inFlightProbes() {
        synchronized (stateLock) {
            return inFlightProbes;
        }
    }

    int halfOpenSuccesses() {
        synchronized (stateLock) {
            return halfOpenSuccesses;
        }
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

    private record StateSnapshot(State state, long generation) {
    }

    /**
     * 熔断器单次调用许可令牌，绑定发放时的状态代次（{@code generation}）与角色（正常放行 / 半开探测 / 旁路 / 拒绝）。
     */
    public record Permission(boolean permitted, boolean probe, boolean bypass, long generation) {

        public static final Permission DENIED = new Permission(false, false, false, -1L);
        public static final Permission BYPASS = new Permission(true, false, true, -1L);

        public static Permission closed(long generation) {
            return new Permission(true, false, false, generation);
        }

        public static Permission probe(long generation) {
            return new Permission(true, true, false, generation);
        }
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
