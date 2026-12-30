package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 跨实例原生 Redis 分布式锁组件（纯 {@link StringRedisTemplate} 实现，无 Redisson 依赖）。
 * <p>
 * 核心并发安全设计：
 * <ol>
 *   <li>原子加锁（{@code SET key token NX PX leaseMs}）：若拆成先 {@code SETNX} 再 {@code EXPIRE} 两条命令，
 *       进程在两条命令之间崩溃或网络中断会导致锁 Key 永不过期形成死锁；通过单条原子命令将互斥抢占与租约超时绑定，
 *       确保任何异常情况下锁都能到期自动释放；</li>
 *   <li>Lua 原子校验 token 释放：若持锁节点因 GC 停顿或慢查询超过租约时间，锁已自动过期并可能被其他实例持有；
 *       此时若直接 {@code DEL} 或分两步先 {@code GET} 再 {@code DEL}（两步间隙仍可能易主），都会误删他人正在持有的锁。
 *       借助 Redis 单线程原子执行 Lua 脚本，将“校验 value 等于自身随机 token”与 {@code DEL} 合成不可分割的操作，
 *       彻底杜绝误删他人锁；</li>
 *   <li>明确区分锁竞争（{@link Status#CONTENDED}）与 Redis 异常（{@link Status#ERROR}）：
 *       竞争表示其他实例正在回源，值得短暂退避后 Double-Check L2 Redis；而 Redis 连接超时/故障时继续等待
 *       只会白白叠加请求延迟（如 {@code 5 * 30ms}）且无法指望回填 L2，必须由调用方立即 fail-open 降级回源。</li>
 * </ol>
 */
@Component
public class RouteDistributedLock {

    public static final String ACQUIRE_REQUESTS_METRIC = "campaignlink.cache.lock.acquire.requests";
    public static final String RELEASE_REQUESTS_METRIC = "campaignlink.cache.lock.release.requests";
    public static final String FALLBACK_METRIC = "campaignlink.cache.lock.fallback";
    public static final String RESULT_TAG = "result";

    static final String UNLOCK_LUA_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            else
                return 0
            end
            """;

    static final DefaultRedisScript<Long> UNLOCK_SCRIPT = createUnlockScript();

    private static final Logger log = LoggerFactory.getLogger(RouteDistributedLock.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final DistributedLockProperties properties;
    private final RedisCircuitBreaker circuitBreaker;
    private final Counter acquireAcquiredCounter;
    private final Counter acquireContendedCounter;
    private final Counter acquireBypassCounter;
    private final Counter acquireCircuitOpenCounter;
    private final Counter acquireErrorCounter;
    private final Counter releaseReleasedCounter;
    private final Counter releaseExpiredCounter;
    private final Counter releaseCircuitOpenCounter;
    private final Counter releaseErrorCounter;
    private final Counter fallbackCounter;

    public RouteDistributedLock(
            StringRedisTemplate stringRedisTemplate,
            DistributedLockProperties properties,
            RedisCircuitBreaker circuitBreaker,
            MeterRegistry meterRegistry
    ) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.acquireAcquiredCounter = registerAcquireCounter(meterRegistry, "acquired");
        this.acquireContendedCounter = registerAcquireCounter(meterRegistry, "contended");
        this.acquireBypassCounter = registerAcquireCounter(meterRegistry, "bypass");
        this.acquireCircuitOpenCounter = registerAcquireCounter(meterRegistry, "circuit_open");
        this.acquireErrorCounter = registerAcquireCounter(meterRegistry, "error");
        this.releaseReleasedCounter = registerReleaseCounter(meterRegistry, "released");
        this.releaseExpiredCounter = registerReleaseCounter(meterRegistry, "expired");
        this.releaseCircuitOpenCounter = registerReleaseCounter(meterRegistry, "circuit_open");
        this.releaseErrorCounter = registerReleaseCounter(meterRegistry, "error");
        this.fallbackCounter = Counter.builder(FALLBACK_METRIC)
                .description("Number of route cache loads that fell back to database after exhausting distributed lock retries")
                .register(meterRegistry);
    }

    /**
     * 尝试以原子命令 {@code SET key token NX PX leaseMs} 获取指定短码的回源分布式锁。
     * <p>
     * 每次加锁生成独立随机 UUID 作为持有者 token，用于释放阶段原子校验归属权；
     * Redis 异常时返回 {@link Status#ERROR} 而非 {@link Status#CONTENDED}，便于调用方立即降级回源、避免空等退避。
     */
    public LockAttempt tryAcquire(String shortCode) {
        if (!properties.enabled()) {
            acquireBypassCounter.increment();
            return LockAttempt.bypassed();
        }
        // 非法空白短码直接旁路，不触碰 Redis 也不污染锁指标
        if (shortCode == null || shortCode.isBlank()) {
            return LockAttempt.bypassed();
        }

        // Redis 熔断打开时直接短路并返回 CIRCUIT_OPEN，由调用方 0 退避立即 fail-open 回源
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            acquireCircuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由分布式锁获取，立即降级回源数据库: shortCode={}", shortCode);
            return LockAttempt.circuitOpen();
        }

        String key = buildKey(shortCode);
        String token = UUID.randomUUID().toString();
        Duration lease = Duration.ofMillis(properties.leaseMs());
        try {
            // 底层发送单条原子命令 SET key token PX leaseMs NX，避免 SETNX + EXPIRE 拆分导致的崩溃死锁风险
            Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, token, lease);
            // 无论是成功抢锁还是发生锁竞争（CONTENDED），都说明 Redis 正常响应，必须记录熔断器成功
            circuitBreaker.onSuccess(permission);
            if (Boolean.TRUE.equals(acquired)) {
                acquireAcquiredCounter.increment();
                return LockAttempt.acquired(token);
            }
            acquireContendedCounter.increment();
            return LockAttempt.contended();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            acquireErrorCounter.increment();
            log.warn(
                    "获取 L2 Redis 路由分布式锁失败，立即降级回源数据库: shortCode={}, key={}, leaseMs={}",
                    shortCode,
                    key,
                    properties.leaseMs(),
                    exception
            );
            return LockAttempt.error();
        }
    }

    /**
     * 通过 Lua 脚本原子校验 token 后释放分布式锁。
     * <p>
     * 严禁直接调用 {@code DEL}：当本节点因慢查询或停顿导致租约到期后，锁可能已被其他节点重新获取；
     * Lua 脚本保证“比对 token 归属”与“删除 Key”在 Redis 单线程内原子完成，若返回 0 说明锁已过期或易主，
     * 安全保护他人持有的锁不被误删。任何 Redis 异常均仅记日志与指标，绝不向外抛异常。
     */
    public void release(String shortCode, String token) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank() || token == null || token.isBlank()) {
            return;
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            releaseCircuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由分布式锁释放，依赖租约 PX 自动过期: shortCode={}", shortCode);
            return;
        }

        String key = buildKey(shortCode);
        try {
            Long deleted = stringRedisTemplate.execute(UNLOCK_SCRIPT, List.of(key), token);
            circuitBreaker.onSuccess(permission);
            if (deleted != null && deleted > 0L) {
                releaseReleasedCounter.increment();
            } else {
                releaseExpiredCounter.increment();
                log.warn(
                        "释放 L2 Redis 路由分布式锁时未命中自身 token（锁已过期或被其他实例持有，已避免误删）: shortCode={}, key={}",
                        shortCode,
                        key
                );
            }
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            releaseErrorCounter.increment();
            log.warn(
                    "释放 L2 Redis 路由分布式锁失败，已忽略并依赖租约自动过期: shortCode={}, key={}",
                    shortCode,
                    key,
                    exception
            );
        }
    }

    public int retryMaxAttempts() {
        return properties.retryMaxAttempts();
    }

    public long retryWaitMs() {
        return properties.retryWaitMs();
    }

    /**
     * 记录一次分布式锁竞争退避重试耗尽后的 fail-open 兜底回源。
     */
    public void recordFallback() {
        fallbackCounter.increment();
    }

    String buildKey(String shortCode) {
        return properties.keyPrefix() + shortCode;
    }

    private static DefaultRedisScript<Long> createUnlockScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(UNLOCK_LUA_SCRIPT);
        script.setResultType(Long.class);
        return script;
    }

    private static Counter registerAcquireCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(ACQUIRE_REQUESTS_METRIC)
                .description("Number of L2 Redis route distributed lock acquire attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerReleaseCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(RELEASE_REQUESTS_METRIC)
                .description("Number of L2 Redis route distributed lock release attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    public enum Status {
        ACQUIRED,
        CONTENDED,
        BYPASSED,
        CIRCUIT_OPEN,
        ERROR
    }

    public record LockAttempt(Status status, String token) {
        public LockAttempt {
            Objects.requireNonNull(status, "status must not be null");
        }

        public static LockAttempt acquired(String token) {
            return new LockAttempt(Status.ACQUIRED, Objects.requireNonNull(token, "token must not be null"));
        }

        public static LockAttempt contended() {
            return new LockAttempt(Status.CONTENDED, null);
        }

        public static LockAttempt bypassed() {
            return new LockAttempt(Status.BYPASSED, null);
        }

        public static LockAttempt circuitOpen() {
            return new LockAttempt(Status.CIRCUIT_OPEN, null);
        }

        public static LockAttempt error() {
            return new LockAttempt(Status.ERROR, null);
        }
    }
}
