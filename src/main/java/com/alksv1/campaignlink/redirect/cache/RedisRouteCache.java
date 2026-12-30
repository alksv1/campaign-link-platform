package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

@Component
public class RedisRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l2.requests";
    public static final String WRITE_FAILED_METRIC = "campaignlink.cache.l2.write.failed";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l2.evict.requests";
    public static final String EVICT_FAILED_METRIC = "campaignlink.cache.l2.evict.failed";
    public static final String RESULT_TAG = "result";
    public static final int EVICT_BATCH_SIZE = 500;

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
     * 主动失效单条短码对应的 L2 Redis 路由缓存（Cache-Aside 写后删缓存，而非覆盖更新，避免并发写交错污染缓存）。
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
        try {
            stringRedisTemplate.delete(key);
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
     * 批量主动失效多个短码对应的 L2 Redis 路由缓存。
     * 先去重并过滤空值，再按 {@value #EVICT_BATCH_SIZE} 条/批执行 DEL，避免单次大命令阻塞 Redis；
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

        List<String> keys = shortCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .map(this::buildKey)
                .toList();
        if (keys.isEmpty()) {
            return;
        }

        int totalBatches = (keys.size() + EVICT_BATCH_SIZE - 1) / EVICT_BATCH_SIZE;
        int failedBatches = 0;
        for (int start = 0; start < keys.size(); start += EVICT_BATCH_SIZE) {
            int end = Math.min(start + EVICT_BATCH_SIZE, keys.size());
            List<String> batch = List.copyOf(keys.subList(start, end));
            RedisCircuitBreaker.Permission permission = circuitBreaker.tryAcquirePermission();
            if (!permission.permitted()) {
                evictCircuitOpenCounter.increment();
                log.debug(
                        "Redis 熔断器已打开，短路跳过剩余 L2 Redis 路由缓存批量删除: remainingKeys={}, batchIndex={}/{}",
                        keys.size() - start,
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches
                );
                break;
            }
            try {
                stringRedisTemplate.delete(batch);
                circuitBreaker.onSuccess(permission);
                evictSuccessCounter.increment();
            } catch (RuntimeException exception) {
                circuitBreaker.onFailure(permission);
                failedBatches++;
                evictErrorCounter.increment();
                evictFailedCounter.increment();
                log.warn(
                        "批量删除 L2 Redis 路由缓存失败，已忽略并继续后续批次: batchSize={}, batchIndex={}/{}, sampleKey={}",
                        batch.size(),
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches,
                        batch.getFirst(),
                        exception
                );
            }
        }

        if (failedBatches > 0) {
            log.warn(
                    "批量删除 L2 Redis 路由缓存存在失败批次: totalKeys={}, totalBatches={}, failedBatches={}, sampleKey={}",
                    keys.size(),
                    totalBatches,
                    failedBatches,
                    keys.getFirst()
            );
        }
    }

    String buildKey(String shortCode) {
        return properties.keyPrefix() + shortCode;
    }

    Duration computeTtl() {
        long ttlSeconds = properties.ttlSeconds();
        long jitterSeconds = properties.jitterSeconds();
        long extraSeconds = jitterSeconds > 0
                ? ThreadLocalRandom.current().nextLong(jitterSeconds + 1)
                : 0L;
        return Duration.ofSeconds(ttlSeconds + extraSeconds);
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
}
