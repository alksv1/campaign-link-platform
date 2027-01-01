package com.alksv1.campaignlink.redirect.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongUnaryOperator;

/**
 * 基于 Caffeine 的有界 L1 JVM 本地路由缓存（支持逻辑过期与 Redis 故障期陈旧读兜底）。
 */
@Component
public class LocalRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l1.requests";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l1.evict.requests";
    public static final String BACKFILL_SKIPPED_METRIC = "campaignlink.cache.l1.backfill.skipped";
    public static final String SIZE_METRIC = "campaignlink.cache.l1.size";
    public static final String RESULT_TAG = "result";

    static final int STRIPE_COUNT = 256;

    private final L1RouteCacheProperties properties;
    private final Ticker ticker;
    private final LongUnaryOperator jitterSecondsProvider;
    private final Cache<String, LocalRouteEntry> cache;
    private final Object[] stripeLocks;
    private final long[] stripeGenerations;

    private final Counter hitCounter;
    private final Counter staleHitCounter;
    private final Counter missCounter;
    private final Counter bypassCounter;
    private final Counter evictSuccessCounter;
    private final Counter evictBypassCounter;
    private final Counter backfillSkippedCounter;

    @Autowired
    public LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry) {
        this(properties, meterRegistry, Ticker.systemTicker(), LocalRouteCache::defaultJitterSeconds);
    }

    public LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry, Ticker ticker) {
        this(properties, meterRegistry, ticker, LocalRouteCache::defaultJitterSeconds);
    }

    public LocalRouteCache(
            L1RouteCacheProperties properties,
            MeterRegistry meterRegistry,
            Ticker ticker,
            LongUnaryOperator jitterSecondsProvider
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.ticker = Objects.requireNonNull(ticker, "ticker must not be null");
        this.jitterSecondsProvider = Objects.requireNonNull(
                jitterSecondsProvider,
                "jitterSecondsProvider must not be null"
        );

        this.cache = Caffeine.newBuilder()
                .maximumSize(properties.maxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.physicalTtlSeconds()))
                .ticker(ticker)
                .build();
        this.stripeLocks = new Object[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripeLocks[i] = new Object();
        }
        this.stripeGenerations = new long[STRIPE_COUNT];

        this.hitCounter = registerRequestCounter(meterRegistry, "hit");
        this.staleHitCounter = registerRequestCounter(meterRegistry, "stale_hit");
        this.missCounter = registerRequestCounter(meterRegistry, "miss");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        this.evictSuccessCounter = registerEvictCounter(meterRegistry, "success");
        this.evictBypassCounter = registerEvictCounter(meterRegistry, "bypass");
        this.backfillSkippedCounter = Counter.builder(BACKFILL_SKIPPED_METRIC)
                .description("Number of L1 Caffeine route cache backfill writes skipped due to concurrent invalidation")
                .register(meterRegistry);
        Gauge.builder(SIZE_METRIC, this.cache, Cache::estimatedSize)
                .description("Estimated number of entries currently stored in L1 Caffeine route cache")
                .register(meterRegistry);
    }

    public LookupResult lookup(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return LookupResult.bypass();
        }
        if (shortCode == null || shortCode.isBlank()) {
            return LookupResult.miss();
        }

        LocalRouteEntry entry = cache.getIfPresent(shortCode);
        if (entry == null) {
            missCounter.increment();
            return LookupResult.miss();
        }

        if (!properties.logicalExpireEnabled() || (ticker.read() - entry.logicalExpireAtNanos()) < 0L) {
            hitCounter.increment();
            return LookupResult.freshHit(entry.snapshot());
        }

        staleHitCounter.increment();
        return LookupResult.staleHit(entry.snapshot());
    }

    public long currentInvalidationGeneration(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return 0L;
        }
        int stripe = stripeIndex(shortCode);
        synchronized (stripeLocks[stripe]) {
            return stripeGenerations[stripe];
        }
    }

    public void put(RouteSnapshot snapshot) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return;
        }
        String shortCode = snapshot.shortCode();
        int stripe = stripeIndex(shortCode);
        synchronized (stripeLocks[stripe]) {
            long logicalExpireAtNanos = properties.logicalExpireEnabled()
                    ? computeLogicalExpireAtNanos()
                    : 0L;
            cache.put(shortCode, new LocalRouteEntry(snapshot, logicalExpireAtNanos));
        }
    }

    public boolean putIfUnchanged(RouteSnapshot snapshot, long expectedGeneration) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return false;
        }
        String shortCode = snapshot.shortCode();
        int stripe = stripeIndex(shortCode);
        synchronized (stripeLocks[stripe]) {
            if (stripeGenerations[stripe] != expectedGeneration) {
                backfillSkippedCounter.increment();
                return false;
            }
            long logicalExpireAtNanos = properties.logicalExpireEnabled()
                    ? computeLogicalExpireAtNanos()
                    : 0L;
            cache.put(shortCode, new LocalRouteEntry(snapshot, logicalExpireAtNanos));
            return true;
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
        int stripe = stripeIndex(shortCode);
        synchronized (stripeLocks[stripe]) {
            stripeGenerations[stripe]++;
            cache.invalidate(shortCode);
        }
        evictSuccessCounter.increment();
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
        for (String shortCode : validCodes) {
            int stripe = stripeIndex(shortCode);
            synchronized (stripeLocks[stripe]) {
                stripeGenerations[stripe]++;
                cache.invalidate(shortCode);
            }
        }
        evictSuccessCounter.increment();
    }

    static int stripeIndex(String shortCode) {
        return (shortCode.hashCode() & 0x7fffffff) % STRIPE_COUNT;
    }

    void cleanUp() {
        cache.cleanUp();
    }

    private long computeLogicalExpireAtNanos() {
        long maxJitterSeconds = properties.logicalTtlJitterSeconds();
        long rawJitter = maxJitterSeconds > 0 ? jitterSecondsProvider.applyAsLong(maxJitterSeconds) : 0L;
        long clampedJitter = Math.max(0L, Math.min(rawJitter, maxJitterSeconds));
        long logicalTtlSeconds = Math.addExact(properties.ttlSeconds(), clampedJitter);
        return ticker.read() + TimeUnit.SECONDS.toNanos(logicalTtlSeconds);
    }

    private static long defaultJitterSeconds(long maxJitterSeconds) {
        return ThreadLocalRandom.current().nextLong(maxJitterSeconds + 1);
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache read attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerEvictCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(EVICT_REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache eviction attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private record LocalRouteEntry(RouteSnapshot snapshot, long logicalExpireAtNanos) {
    }

    public enum LookupStatus {
        FRESH_HIT,
        STALE_HIT,
        MISS,
        BYPASS
    }

    public record LookupResult(LookupStatus status, RouteSnapshot snapshot) {

        private static final LookupResult MISS_RESULT = new LookupResult(LookupStatus.MISS, null);
        private static final LookupResult BYPASS_RESULT = new LookupResult(LookupStatus.BYPASS, null);

        public LookupResult {
            Objects.requireNonNull(status, "status must not be null");
            if ((status == LookupStatus.FRESH_HIT || status == LookupStatus.STALE_HIT) && snapshot == null) {
                throw new IllegalArgumentException("snapshot must not be null for hit lookup results");
            }
            if ((status == LookupStatus.MISS || status == LookupStatus.BYPASS) && snapshot != null) {
                throw new IllegalArgumentException("snapshot must be null for miss or bypass lookup results");
            }
        }

        public static LookupResult freshHit(RouteSnapshot snapshot) {
            return new LookupResult(LookupStatus.FRESH_HIT, snapshot);
        }

        public static LookupResult staleHit(RouteSnapshot snapshot) {
            return new LookupResult(LookupStatus.STALE_HIT, snapshot);
        }

        public static LookupResult miss() {
            return MISS_RESULT;
        }

        public static LookupResult bypass() {
            return BYPASS_RESULT;
        }

        public Optional<RouteSnapshot> optionalSnapshot() {
            return Optional.ofNullable(snapshot);
        }
    }
}
