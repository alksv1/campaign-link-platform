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

/**
 * 基于 Redis 的 L2 路由快照缓存：简洁的 GET / SET（随机抖动 TTL） / DEL 操作，受 {@link RedisCircuitBreaker} 保护并在异常时 fail-open。
 */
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
        if (shortCode == null || shortCode.isBlank()) {
            return Optional.empty();
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            circuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存读取: shortCode={}", shortCode);
            return Optional.empty();
        }

        String key = buildKey(shortCode);
        String payload;
        try {
            payload = stringRedisTemplate.opsForValue().get(key);
            circuitBreaker.onSuccess();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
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
            payload = objectMapper.writeValueAsString(snapshot);
        } catch (RuntimeException exception) {
            writeFailedCounter.increment();
            log.warn("序列化 L2 Redis 路由缓存失败，已忽略: shortCode={}, key={}", snapshot.shortCode(), key, exception);
            return;
        }

        if (!circuitBreaker.tryAcquirePermission()) {
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存写入: shortCode={}, key={}", snapshot.shortCode(), key);
            return;
        }

        try {
            stringRedisTemplate.opsForValue().set(key, payload, ttl);
            circuitBreaker.onSuccess();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            writeFailedCounter.increment();
            log.warn(
                    "写入 L2 Redis 路由缓存失败，已忽略: shortCode={}, key={}, ttlSeconds={}",
                    snapshot.shortCode(),
                    key,
                    ttl.toSeconds(),
                    exception
            );
        }
    }

    public void evict(String shortCode) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            evictCircuitOpenCounter.increment();
            log.debug("Redis 熔断器已打开，短路跳过 L2 Redis 路由缓存删除: shortCode={}", shortCode);
            return;
        }

        String key = buildKey(shortCode);
        try {
            stringRedisTemplate.delete(key);
            circuitBreaker.onSuccess();
            evictSuccessCounter.increment();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            evictErrorCounter.increment();
            evictFailedCounter.increment();
            log.warn("删除 L2 Redis 路由缓存失败，已忽略: shortCode={}, key={}", shortCode, key, exception);
        }
    }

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
        for (int start = 0; start < validCodes.size(); start += EVICT_BATCH_SIZE) {
            int end = Math.min(start + EVICT_BATCH_SIZE, validCodes.size());
            if (!circuitBreaker.tryAcquirePermission()) {
                evictCircuitOpenCounter.increment();
                log.debug(
                        "Redis 熔断器已打开，短路跳过剩余 L2 Redis 路由缓存批量删除: remainingKeys={}, batchIndex={}/{}",
                        validCodes.size() - start,
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches
                );
                break;
            }
            List<String> batchKeys = validCodes.subList(start, end).stream()
                    .map(this::buildKey)
                    .toList();
            try {
                stringRedisTemplate.delete(batchKeys);
                circuitBreaker.onSuccess();
                evictSuccessCounter.increment();
            } catch (RuntimeException exception) {
                circuitBreaker.onFailure(exception);
                failedBatches++;
                evictErrorCounter.increment();
                evictFailedCounter.increment();
                log.warn(
                        "批量删除 L2 Redis 路由缓存失败，已忽略并继续后续批次: batchSize={}, batchIndex={}/{}, sampleKey={}",
                        batchKeys.size(),
                        (start / EVICT_BATCH_SIZE) + 1,
                        totalBatches,
                        batchKeys.getFirst(),
                        exception
                );
            }
        }

        if (failedBatches > 0) {
            log.warn(
                    "批量删除 L2 Redis 路由缓存存在失败批次: totalKeys={}, totalBatches={}, failedBatches={}",
                    validCodes.size(),
                    totalBatches,
                    failedBatches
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
