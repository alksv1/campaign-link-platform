package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class RedisRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l2.requests";
    public static final String WRITE_FAILED_METRIC = "campaignlink.cache.l2.write.failed";
    public static final String BACKFILL_SKIPPED_METRIC = "campaignlink.cache.l2.backfill.skipped";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l2.evict.requests";
    public static final String EVICT_FAILED_METRIC = "campaignlink.cache.l2.evict.failed";
    public static final String RESULT_TAG = "result";
    public static final int EVICT_BATCH_SIZE = 500;

    static final String INVALIDATION_KEY_SEGMENT = "inv:";
    static final long MIN_INVALIDATION_TOKEN_TTL_SECONDS = 300L;

    /**
     * 原子删除路由快照并单调推进对应短码的失效版本号（同时刷新短期 TTL），
     * 防止“已删除 L2 但尚未推进版本号”间隙内被在途 DB 回源线程把旧快照重新写回 L2。
     * <p>
     * {@code KEYS} 按 {@code [routeKey1, invKey1, routeKey2, invKey2, ...]} 成对传入；
     * {@code ARGV[1]} 为失效版本号 TTL（秒），{@code ARGV[2]} 为当前毫秒时间戳下限（避免 TTL 过期后发生 1->过期->1 的 ABA 碰撞）。
     */
    static final String EVICT_AND_BUMP_LUA_SCRIPT = """
            local ttl = tonumber(ARGV[1])
            local minVersion = tonumber(ARGV[2]) or 1
            local evicted = 0
            for i = 1, #KEYS, 2 do
                redis.call('DEL', KEYS[i])
                local raw = redis.call('GET', KEYS[i + 1])
                local current = (raw and tonumber(raw)) or 0
                local nextVersion = current + 1
                if nextVersion < minVersion then
                    nextVersion = minVersion
                end
                redis.call('SET', KEYS[i + 1], string.format('%.0f', nextVersion), 'EX', ttl)
                evicted = evicted + 1
            end
            return evicted
            """;

    /**
     * 条件回填共享 L2 路由缓存：仅当 Redis 中的短码失效版本号仍等于回源 MySQL 前采样的 {@code ARGV[3]} 时，
     * 才原子执行 {@code SET KEYS[1] payload EX ttl}；若回源期间发生过写失效（本实例或跨实例），
     * 直接返回 {@code 0} 拒绝把陈旧快照复活进 L2。
     */
    static final String PUT_IF_UNCHANGED_LUA_SCRIPT = """
            local raw = redis.call('GET', KEYS[2])
            local current = 0
            if raw then
                current = tonumber(raw)
                if current == nil then
                    return 0
                end
            end
            local expected = tonumber(ARGV[3])
            if expected == nil or current ~= expected then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
            return 1
            """;

    static final DefaultRedisScript<Long> EVICT_AND_BUMP_SCRIPT = createLongScript(EVICT_AND_BUMP_LUA_SCRIPT);
    static final DefaultRedisScript<Long> PUT_IF_UNCHANGED_SCRIPT = createLongScript(PUT_IF_UNCHANGED_LUA_SCRIPT);

    private static final Logger log = LoggerFactory.getLogger(RedisRouteCache.class);

    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final L2RouteCacheProperties properties;
    private final RedisCircuitBreaker circuitBreaker;
    private final Counter hitCounter;
    private final Counter missCounter;
    private final Counter bypassCounter;
    private final Counter circuitOpenCounter;
    private final Counter errorCounter;
    private final Counter writeFailedCounter;
    private final Counter backfillSkippedCounter;
    private final Counter evictSuccessCounter;
    private final Counter evictBypassCounter;
    private final Counter evictCircuitOpenCounter;
    private final Counter evictErrorCounter;
    private final Counter evictFailedCounter;

    public RedisRouteCache(
            StringRedisTemplate stringRedisTemplate,
            ObjectMapper objectMapper,
            L2RouteCacheProperties properties,
            RedisCircuitBreaker circuitBreaker,
            MeterRegistry meterRegistry
    ) {
        this.stringRedisTemplate = Objects.requireNonNull(stringRedisTemplate, "stringRedisTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.circuitBreaker = Objects.requireNonNull(circuitBreaker, "circuitBreaker must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.hitCounter = registerRequestCounter(meterRegistry, "hit");
        this.missCounter = registerRequestCounter(meterRegistry, "miss");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        this.circuitOpenCounter = registerRequestCounter(meterRegistry, "circuit_open");
        this.errorCounter = registerRequestCounter(meterRegistry, "error");
        this.writeFailedCounter = Counter.builder(WRITE_FAILED_METRIC)
                .description("Number of failed L2 Redis route cache write attempts")
                .register(meterRegistry);
        this.backfillSkippedCounter = Counter.builder(BACKFILL_SKIPPED_METRIC)
                .description("Number of stale L2 Redis route cache backfills skipped due to concurrent invalidation")
                .register(meterRegistry);
        this.evictSuccessCounter = registerEvictCounter(meterRegistry, "success");
        this.evictBypassCounter = registerEvictCounter(meterRegistry, "bypass");
        this.evictCircuitOpenCounter = registerEvictCounter(meterRegistry, "circuit_open");
        this.evictErrorCounter = registerEvictCounter(meterRegistry, "error");
        this.evictFailedCounter = Counter.builder(EVICT_FAILED_METRIC)
                .description("Number of failed L2 Redis route cache eviction attempts")
                .register(meterRegistry);
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public Optional<RouteSnapshot> get(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return Optional.empty();
        }
        // 非法空白短码直接短路返回，不触碰 Redis 也不计入 miss，避免拉低真实缓存命中率
        if (shortCode == null || shortCode.isBlank()) {
            return Optional.empty();
        }

        // Redis 熔断打开时直接短路返回，避免在超时窗口内阻塞跳转请求
        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            circuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存读取，直接降级回源数据库: shortCode={}", shortCode);
            return Optional.empty();
        }

        String key = buildKey(shortCode);
        String payload;
        try {
            payload = stringRedisTemplate.opsForValue().get(key);
            // Redis 命令成功返回即视为底层 Redis 健康，后续 JSON 反序列化损坏不得误触发 Redis 熔断
            circuitBreaker.onSuccess(permission);
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            errorCounter.increment();
            log.warn("读取 L2 Redis 路由缓存失败，降级回源数据库: shortCode={}, key={}", shortCode, key, exception);
            return Optional.empty();
        }

        if (payload == null) {
            missCounter.increment();
            return Optional.empty();
        }

        try {
            RouteSnapshot snapshot = objectMapper.readValue(payload, RouteSnapshot.class);
            if (!isValidSnapshot(snapshot, shortCode)) {
                errorCounter.increment();
                log.warn("L2 Redis 路由缓存快照字段不完整或短码不匹配，降级回源数据库: shortCode={}, key={}", shortCode, key);
                return Optional.empty();
            }
            hitCounter.increment();
            return Optional.of(snapshot);
        } catch (RuntimeException exception) {
            errorCounter.increment();
            log.warn("反序列化 L2 Redis 路由缓存失败，降级回源数据库: shortCode={}, key={}", shortCode, key, exception);
            return Optional.empty();
        }
    }

    public void put(RouteSnapshot snapshot) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return;
        }

        String key = buildKey(snapshot.shortCode());
        Duration ttl = computeTtl();
        String payload;
        try {
            // 先在本地完成 JSON 序列化，序列化异常不属于 Redis 故障，不消耗熔断器许可也不计入 Redis 失败
            payload = objectMapper.writeValueAsString(snapshot);
        } catch (RuntimeException exception) {
            writeFailedCounter.increment();
            log.warn(
                    "序列化 L2 Redis 路由缓存失败，已忽略以保障 302 跳转: shortCode={}, key={}, ttlSeconds={}",
                    snapshot.shortCode(),
                    key,
                    ttl.toSeconds(),
                    exception
            );
            return;
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存写入: shortCode={}, key={}", snapshot.shortCode(), key);
            return;
        }

        try {
            stringRedisTemplate.opsForValue().set(key, payload, ttl);
            circuitBreaker.onSuccess(permission);
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            writeFailedCounter.increment();
            log.warn(
                    "写入 L2 Redis 路由缓存失败，已忽略以保障 302 跳转: shortCode={}, key={}, ttlSeconds={}",
                    snapshot.shortCode(),
                    key,
                    ttl.toSeconds(),
                    exception
            );
        }
    }

    /**
     * 读取指定短码当前的共享 Redis 失效版本号，供 DB 回源线程在查询 MySQL 之前采样。
     * <p>
     * 仅在缓存未命中、即将回源 MySQL 时调用，L1/L2 命中热路径零额外 Redis RTT；
     * 若版本号 Key 不存在（从未发生过失效或短期 TTL 已自然过期），返回 {@code OptionalLong.of(0L)}；
     * 若 L2 未开启、熔断打开、Redis 异常或版本号损坏，返回 {@link OptionalLong#empty()} 并保持 fail-open。
     */
    public OptionalLong currentInvalidationVersion(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return OptionalLong.empty();
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由失效版本号读取: shortCode={}", shortCode);
            return OptionalLong.empty();
        }

        String invKey = buildInvalidationKey(shortCode);
        String raw;
        try {
            raw = stringRedisTemplate.opsForValue().get(invKey);
            circuitBreaker.onSuccess(permission);
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            log.warn(
                    "读取 L2 Redis 路由失效版本号失败，已降级跳过本次 L2 回填: shortCode={}, key={}",
                    shortCode,
                    invKey,
                    exception
            );
            return OptionalLong.empty();
        }

        if (raw == null) {
            return OptionalLong.of(0L);
        }

        try {
            long version = Long.parseLong(raw);
            if (version < 0L) {
                log.warn(
                        "L2 Redis 路由失效版本号非法，已跳过本次 L2 回填: shortCode={}, key={}, raw={}",
                        shortCode,
                        invKey,
                        raw
                );
                return OptionalLong.empty();
            }
            return OptionalLong.of(version);
        } catch (NumberFormatException exception) {
            log.warn(
                    "解析 L2 Redis 路由失效版本号失败，已跳过本次 L2 回填: shortCode={}, key={}, raw={}",
                    shortCode,
                    invKey,
                    raw,
                    exception
            );
            return OptionalLong.empty();
        }
    }

    /**
     * 通过 Redis Lua 脚本原子校验失效版本号后条件回填 L2 路由缓存：
     * 仅当 {@code cl:route:inv:{shortCode}} 仍等于回源前采样的 {@code expectedInvalidationVersion} 时才写入快照，
     * 防止挂起的 DB 回源线程在并发写失效（{@code PATCH DISABLED} / {@code PUT PAUSED}）之后把旧快照复活进 L2。
     */
    public PutResult putIfUnchanged(RouteSnapshot snapshot, long expectedInvalidationVersion) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return PutResult.SKIPPED_DISABLED;
        }

        String key = buildKey(snapshot.shortCode());
        String invKey = buildInvalidationKey(snapshot.shortCode());
        Duration ttl = computeTtl();
        String payload;
        try {
            // 先在本地完成 JSON 序列化，序列化异常不属于 Redis 故障，不消耗熔断器许可也不计入 Redis 失败
            payload = objectMapper.writeValueAsString(snapshot);
        } catch (RuntimeException exception) {
            writeFailedCounter.increment();
            log.warn(
                    "序列化 L2 Redis 路由缓存失败，已忽略以保障 302 跳转: shortCode={}, key={}, ttlSeconds={}",
                    snapshot.shortCode(),
                    key,
                    ttl.toSeconds(),
                    exception
            );
            return PutResult.FAILED;
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存条件写入: shortCode={}, key={}", snapshot.shortCode(), key);
            return PutResult.SKIPPED_CIRCUIT_OPEN;
        }

        try {
            Long written = stringRedisTemplate.execute(
                    PUT_IF_UNCHANGED_SCRIPT,
                    List.of(key, invKey),
                    payload,
                    String.valueOf(ttl.toSeconds()),
                    String.valueOf(expectedInvalidationVersion)
            );
            circuitBreaker.onSuccess(permission);
            if (Long.valueOf(1L).equals(written)) {
                return PutResult.WRITTEN;
            }
            if (Long.valueOf(0L).equals(written)) {
                backfillSkippedCounter.increment();
                log.debug(
                        "检测到并发写失效已推进 Redis 失效版本号，已跳过陈旧 L2 路由缓存回填: shortCode={}, expectedVersion={}",
                        snapshot.shortCode(),
                        expectedInvalidationVersion
                );
                return PutResult.SKIPPED_STALE;
            }
            writeFailedCounter.increment();
            log.warn(
                    "条件写入 L2 Redis 路由缓存返回异常结果，已忽略以保障 302 跳转: shortCode={}, key={}, result={}",
                    snapshot.shortCode(),
                    key,
                    written
            );
            return PutResult.FAILED;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            writeFailedCounter.increment();
            log.warn(
                    "条件写入 L2 Redis 路由缓存失败，已忽略以保障 302 跳转: shortCode={}, key={}, ttlSeconds={}",
                    snapshot.shortCode(),
                    key,
                    ttl.toSeconds(),
                    exception
            );
            return PutResult.FAILED;
        }
    }

    /**
     * 记录一次因单机本机失效代次提前变化而被拦截跳过的 L2 陈旧回填。
     */
    public void recordBackfillSkipped() {
        backfillSkippedCounter.increment();
    }

    /**
     * 主动失效单条短码对应的 L2 Redis 路由缓存（原子删除路由快照并单调推进失效版本号，阻断在途回源旧值复活）。
     * 缓存删除异常时仅记录告警与指标，不向外抛异常，避免破坏已经提交的写接口响应。
     */
    public void evict(String shortCode) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }

        RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
        if (!permission.permitted()) {
            evictCircuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存删除: shortCode={}", shortCode);
            return;
        }

        String key = buildKey(shortCode);
        String invKey = buildInvalidationKey(shortCode);
        try {
            stringRedisTemplate.execute(
                    EVICT_AND_BUMP_SCRIPT,
                    List.of(key, invKey),
                    String.valueOf(invalidationTokenTtlSeconds()),
                    String.valueOf(minInvalidationVersion())
            );
            circuitBreaker.onSuccess(permission);
            evictSuccessCounter.increment();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(permission);
            evictErrorCounter.increment();
            evictFailedCounter.increment();
            log.warn("删除 L2 Redis 路由缓存失败，已忽略以保障写接口成功响应: shortCode={}, key={}", shortCode, key, exception);
        }
    }

    /**
     * 批量主动失效多个短码对应的 L2 Redis 路由缓存（按批原子删除路由快照并单调推进失效版本号）。
     * 先去重并过滤空值，再按 {@value #EVICT_BATCH_SIZE} 条/批执行 Lua 脚本，避免单次大命令阻塞 Redis；
     * 若单个批次失败，记录告警指标并继续清理后续批次，整体绝不向上抛异常。
     */
    public void evictAll(Collection<String> shortCodes) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }

        List<String> validCodes = shortCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();
        if (validCodes.isEmpty()) {
            return;
        }

        int totalBatches = (validCodes.size() + EVICT_BATCH_SIZE - 1) / EVICT_BATCH_SIZE;
        int failedBatches = 0;
        String invTtlSeconds = String.valueOf(invalidationTokenTtlSeconds());
        String minVersion = String.valueOf(minInvalidationVersion());
        for (int start = 0; start < validCodes.size(); start += EVICT_BATCH_SIZE) {
            int end = Math.min(start + EVICT_BATCH_SIZE, validCodes.size());
            List<String> batchCodes = validCodes.subList(start, end);
            RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
            if (!permission.permitted()) {
                evictCircuitOpenCounter.increment();
                log.debug(
                        "Redis 熔断器已打开，短路跳过剩余 L2 Redis 路由缓存批量删除: remainingKeys={}, batchIndex={}/{}",
                        validCodes.size() - start,
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches
                );
                break;
            }
            List<String> batchKeys = new ArrayList<>(batchCodes.size() * 2);
            for (String code : batchCodes) {
                batchKeys.add(buildKey(code));
                batchKeys.add(buildInvalidationKey(code));
            }
            try {
                stringRedisTemplate.execute(
                        EVICT_AND_BUMP_SCRIPT,
                        batchKeys,
                        invTtlSeconds,
                        minVersion
                );
                circuitBreaker.onSuccess(permission);
                evictSuccessCounter.increment();
            } catch (RuntimeException exception) {
                circuitBreaker.onFailure(permission);
                failedBatches++;
                evictErrorCounter.increment();
                evictFailedCounter.increment();
                log.warn(
                        "批量删除 L2 Redis 路由缓存失败，已忽略并继续后续批次: batchSize={}, batchIndex={}/{}, sampleKey={}",
                        batchCodes.size(),
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches,
                        batchKeys.getFirst(),
                        exception
                );
            }
        }

        if (failedBatches > 0) {
            log.warn(
                    "批量删除 L2 Redis 路由缓存存在失败批次: totalKeys={}, totalBatches={}, failedBatches={}, sampleKey={}",
                    validCodes.size(),
                    totalBatches,
                    failedBatches,
                    buildKey(validCodes.getFirst())
            );
        }
    }

    String buildKey(String shortCode) {
        return properties.keyPrefix() + shortCode;
    }

    String buildInvalidationKey(String shortCode) {
        return properties.keyPrefix() + INVALIDATION_KEY_SEGMENT + shortCode;
    }

    long invalidationTokenTtlSeconds() {
        return Math.max(properties.ttlSeconds() + properties.jitterSeconds(), MIN_INVALIDATION_TOKEN_TTL_SECONDS);
    }

    Duration computeTtl() {
        long ttlSeconds = properties.ttlSeconds();
        long jitterSeconds = properties.jitterSeconds();
        long extraSeconds = jitterSeconds > 0
                ? ThreadLocalRandom.current().nextLong(jitterSeconds + 1)
                : 0L;
        return Duration.ofSeconds(ttlSeconds + extraSeconds);
    }

    private static long minInvalidationVersion() {
        return Math.max(1L, System.currentTimeMillis());
    }

    private static DefaultRedisScript<Long> createLongScript(String scriptText) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(scriptText);
        script.setResultType(Long.class);
        return script;
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of L2 Redis route cache read attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerEvictCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(EVICT_REQUESTS_METRIC)
                .description("Number of L2 Redis route cache eviction attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static boolean isValidSnapshot(RouteSnapshot snapshot, String expectedShortCode) {
        return snapshot != null
                && snapshot.campaignId() != null
                && snapshot.trackingLinkId() != null
                && Objects.equals(expectedShortCode, snapshot.shortCode())
                && snapshot.channel() != null
                && snapshot.targetUrl() != null
                && snapshot.linkStatus() != null
                && snapshot.campaignStatus() != null;
    }

    public enum PutResult {
        WRITTEN,
        SKIPPED_STALE,
        SKIPPED_DISABLED,
        SKIPPED_CIRCUIT_OPEN,
        FAILED
    }
}
