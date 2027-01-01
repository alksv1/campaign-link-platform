package com.alksv1.campaignlink.shortlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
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

    public static final String REQUESTS_METRIC = "redirect.cache.l2.requests";
    public static final String WRITE_FAILED_METRIC = "redirect.cache.l2.write.failed";
    public static final String BACKFILL_SKIPPED_METRIC = "redirect.cache.l2.backfill.skipped";
    public static final String EVICT_REQUESTS_METRIC = "redirect.cache.l2.evict.requests";
    public static final String EVICT_FAILED_METRIC = "redirect.cache.l2.evict.failed";
    public static final String RESULT_TAG = "result";
    public static final long INVALIDATION_VERSION_UNKNOWN = -1L;

    static final String INVALIDATION_KEY_SEGMENT = "inv:";
    static final long MIN_INVALIDATION_TTL_SECONDS = 600L;

    static final String EVICT_LUA_SCRIPT = """
            redis.call('DEL', KEYS[1])
            local version = redis.call('INCR', KEYS[2])
            redis.call('EXPIRE', KEYS[2], tonumber(ARGV[1]))
            return version
            """;

    static final String PUT_IF_UNCHANGED_LUA_SCRIPT = """
            local current = tonumber(redis.call('GET', KEYS[2]) or '0')
            if current == nil or current ~= tonumber(ARGV[3]) then
                return 0
            end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', tonumber(ARGV[2]))
            return 1
            """;

    static final DefaultRedisScript<Long> EVICT_SCRIPT = createLongScript(EVICT_LUA_SCRIPT);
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
                .description("Number of L2 Redis route cache backfill writes skipped due to concurrent invalidation")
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
            log.debug("Redis circuit breaker is open; skipping L2 route cache read: shortCode={}", shortCode);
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
            log.warn("Failed to read L2 Redis route cache; falling back to DB: shortCode={}, key={}", shortCode, key, exception);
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
                log.warn("Invalid or mismatched L2 Redis route snapshot; falling back to DB: shortCode={}, key={}", shortCode, key);
                return Optional.empty();
            }
            hitCounter.increment();
            return Optional.of(snapshot);
        } catch (RuntimeException exception) {
            errorCounter.increment();
            log.warn("Failed to deserialize L2 Redis route snapshot; falling back to DB: shortCode={}, key={}", shortCode, key, exception);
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
            log.warn("Failed to serialize L2 Redis route snapshot: shortCode={}, key={}", snapshot.shortCode(), key, exception);
            return;
        }

        if (!circuitBreaker.tryAcquirePermission()) {
            log.debug("Redis circuit breaker is open; skipping L2 route cache write: shortCode={}, key={}", snapshot.shortCode(), key);
            return;
        }

        try {
            stringRedisTemplate.opsForValue().set(key, payload, ttl);
            circuitBreaker.onSuccess();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            writeFailedCounter.increment();
            log.warn("Failed to write L2 Redis route cache: shortCode={}, key={}, ttlSeconds={}", snapshot.shortCode(), key, ttl.toSeconds(), exception);
        }
    }

    public long currentInvalidationVersion(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return INVALIDATION_VERSION_UNKNOWN;
        }
        if (!circuitBreaker.tryAcquirePermission()) {
            log.debug("Redis circuit breaker is open; skipping invalidation version read: shortCode={}", shortCode);
            return INVALIDATION_VERSION_UNKNOWN;
        }

        String invKey = buildInvalidationKey(shortCode);
        try {
            String raw = stringRedisTemplate.opsForValue().get(invKey);
            circuitBreaker.onSuccess();
            if (raw == null) {
                return 0L;
            }
            long parsed = Long.parseLong(raw);
            if (parsed < 0L) {
                log.warn("Negative invalidation version; skipping conditional backfill: shortCode={}, key={}, value={}", shortCode, invKey, raw);
                return INVALIDATION_VERSION_UNKNOWN;
            }
            return parsed;
        } catch (NumberFormatException exception) {
            log.warn("Malformed invalidation version; skipping conditional backfill: shortCode={}, key={}", shortCode, invKey, exception);
            return INVALIDATION_VERSION_UNKNOWN;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            log.warn("Failed to read invalidation version; skipping conditional backfill: shortCode={}, key={}", shortCode, invKey, exception);
            return INVALIDATION_VERSION_UNKNOWN;
        }
    }

    public BackfillStatus putIfUnchanged(RouteSnapshot snapshot, long expectedVersion) {
        if (!properties.enabled()
                || snapshot == null
                || snapshot.shortCode() == null
                || snapshot.shortCode().isBlank()
                || expectedVersion < 0L) {
            return BackfillStatus.BYPASSED;
        }

        String shortCode = snapshot.shortCode();
        String key = buildKey(shortCode);
        String invKey = buildInvalidationKey(shortCode);
        long ttlSeconds = Math.max(1L, computeTtl().toSeconds());
        String payload;
        try {
            payload = objectMapper.writeValueAsString(snapshot);
        } catch (RuntimeException exception) {
            writeFailedCounter.increment();
            log.warn("Failed to serialize L2 Redis route snapshot: shortCode={}, key={}", shortCode, key, exception);
            return BackfillStatus.BYPASSED;
        }

        if (!circuitBreaker.tryAcquirePermission()) {
            log.debug("Redis circuit breaker is open; skipping L2 conditional backfill: shortCode={}, key={}", shortCode, key);
            return BackfillStatus.BYPASSED;
        }

        try {
            Long result = stringRedisTemplate.execute(
                    PUT_IF_UNCHANGED_SCRIPT,
                    List.of(key, invKey),
                    payload,
                    String.valueOf(ttlSeconds),
                    String.valueOf(expectedVersion)
            );
            circuitBreaker.onSuccess();
            if (Long.valueOf(1L).equals(result)) {
                return BackfillStatus.WRITTEN;
            }
            if (Long.valueOf(0L).equals(result)) {
                backfillSkippedCounter.increment();
                log.debug("Concurrent route invalidation detected; skipped stale L2 backfill: shortCode={}, expectedVersion={}", shortCode, expectedVersion);
                return BackfillStatus.SKIPPED_STALE;
            }
            writeFailedCounter.increment();
            log.warn("Unexpected L2 conditional write result: shortCode={}, key={}, result={}", shortCode, key, result);
            return BackfillStatus.BYPASSED;
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            writeFailedCounter.increment();
            log.warn("Failed L2 conditional route cache write: shortCode={}, key={}, ttlSeconds={}", shortCode, key, ttlSeconds, exception);
            return BackfillStatus.BYPASSED;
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
            log.debug("Redis circuit breaker is open; skipping L2 eviction: shortCode={}", shortCode);
            return;
        }

        String key = buildKey(shortCode);
        String invKey = buildInvalidationKey(shortCode);
        try {
            stringRedisTemplate.execute(
                    EVICT_SCRIPT,
                    List.of(key, invKey),
                    String.valueOf(invalidationTtlSeconds())
            );
            circuitBreaker.onSuccess();
            evictSuccessCounter.increment();
        } catch (RuntimeException exception) {
            circuitBreaker.onFailure(exception);
            evictErrorCounter.increment();
            evictFailedCounter.increment();
            log.warn("Failed to evict L2 Redis route cache: shortCode={}, key={}", shortCode, key, exception);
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

        String invTtlArg = String.valueOf(invalidationTtlSeconds());
        int failedKeys = 0;
        for (int index = 0; index < validCodes.size(); index++) {
            if (!circuitBreaker.tryAcquirePermission()) {
                evictCircuitOpenCounter.increment();
                log.debug("Redis circuit breaker is open; skipping remaining L2 batch evictions: remaining={}", validCodes.size() - index);
                break;
            }
            String shortCode = validCodes.get(index);
            String key = buildKey(shortCode);
            String invKey = buildInvalidationKey(shortCode);
            try {
                stringRedisTemplate.execute(EVICT_SCRIPT, List.of(key, invKey), invTtlArg);
                circuitBreaker.onSuccess();
                evictSuccessCounter.increment();
            } catch (RuntimeException exception) {
                circuitBreaker.onFailure(exception);
                failedKeys++;
                evictErrorCounter.increment();
                evictFailedCounter.increment();
                log.warn("Failed batch L2 eviction for shortCode={}: key={}", shortCode, key, exception);
            }
        }

        if (failedKeys > 0) {
            log.warn("Batch L2 Redis eviction had failures: totalKeys={}, failedKeys={}", validCodes.size(), failedKeys);
        }
    }

    String buildKey(String shortCode) {
        return properties.keyPrefix() + "{" + shortCode + "}";
    }

    String buildInvalidationKey(String shortCode) {
        return properties.keyPrefix() + INVALIDATION_KEY_SEGMENT + "{" + shortCode + "}";
    }

    long invalidationTtlSeconds() {
        long ttlSeconds = properties.ttlSeconds();
        long doubled = ttlSeconds > Long.MAX_VALUE / 2L ? Long.MAX_VALUE : ttlSeconds * 2L;
        return Math.max(doubled, MIN_INVALIDATION_TTL_SECONDS);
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

    private static DefaultRedisScript<Long> createLongScript(String scriptText) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(scriptText);
        script.setResultType(Long.class);
        return script;
    }

    private static boolean isValidSnapshot(RouteSnapshot snapshot, String expectedShortCode) {
        return snapshot != null
                && Objects.equals(expectedShortCode, snapshot.shortCode())
                && snapshot.targetUrl() != null
                && snapshot.status() != null
                && snapshot.policyStatus() != null
                && snapshot.appId() != null
                && snapshot.bizType() != null
                && snapshot.bizId() != null;
    }

    public enum BackfillStatus {
        WRITTEN,
        SKIPPED_STALE,
        BYPASSED
    }
}
