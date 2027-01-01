package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalRouteCacheTest {

    private SimpleMeterRegistry meterRegistry;
    private AtomicLong currentNanos;
    private Ticker fakeTicker;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        currentNanos = new AtomicLong(0L);
        fakeTicker = currentNanos::get;
    }

    @Test
    void bypassesCaffeineCompletelyWhenDisabled() {
        L1RouteCacheProperties disabledProps = new L1RouteCacheProperties(false, 10000, 30);
        LocalRouteCache cache = new LocalRouteCache(disabledProps, meterRegistry, fakeTicker, max -> 0L);

        cache.put(sampleSnapshot("AbCd1234"));
        LocalRouteCache.LookupResult lookupResult = cache.lookup("AbCd1234");
        assertThat(lookupResult.status()).isEqualTo(LocalRouteCache.LookupStatus.BYPASS);
        assertThat(lookupResult.optionalSnapshot()).isEmpty();
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234", "EfGh5678"));
        cache.cleanUp();

        assertThat(requestCount("bypass")).isEqualTo(1.0);
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("stale_hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(evictRequestCount("bypass")).isEqualTo(2.0);
        assertThat(evictRequestCount("success")).isZero();
        assertThat(cacheSize()).isZero();
    }

    @Test
    void skipsMetricsWhenLookupReceivesNullOrBlankShortCode() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        assertThat(cache.lookup(null).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("   ").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("stale_hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(requestCount("bypass")).isZero();
        assertThat(cacheSize()).isZero();
    }

    @Test
    void recordsHitAndMissMetricsAndTracksEstimatedSizeGauge() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        assertThat(cache.lookup("Miss0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        cache.put(null);
        cache.put(sampleSnapshot("   "));

        RouteSnapshot snapshot = sampleSnapshot("Hit00001");
        cache.put(snapshot);
        cache.cleanUp();

        LocalRouteCache.LookupResult cached = cache.lookup("Hit00001");
        assertThat(cached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(cached.optionalSnapshot()).contains(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);
        assertThat(requestCount("stale_hit")).isZero();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void progressesDeterministicallyFromFreshHitToStaleHitToMissWithFakeTicker() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 5, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        RouteSnapshot snapshot = sampleSnapshot("Logic001");
        cache.put(snapshot);

        advanceBy(Duration.ofSeconds(29));
        LocalRouteCache.LookupResult fresh = cache.lookup("Logic001");
        assertThat(fresh.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(fresh.snapshot()).isEqualTo(snapshot);

        advanceBy(Duration.ofSeconds(1));
        LocalRouteCache.LookupResult staleAtBoundary = cache.lookup("Logic001");
        assertThat(staleAtBoundary.status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
        assertThat(staleAtBoundary.snapshot()).isEqualTo(snapshot);

        advanceBy(Duration.ofSeconds(299));
        assertThat(cache.lookup("Logic001").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Logic001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        cache.cleanUp();
        assertThat(cacheSize()).isZero();
    }

    @Test
    void offsetsLogicalExpirationDeterministicallyWithInjectedJitterAndClampsOutOfRangeValues() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 5, 4, 256);
        AtomicLong injectedJitter = new AtomicLong(4L);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> injectedJitter.get());

        cache.put(sampleSnapshot("Jitt0001"));
        advanceBy(Duration.ofSeconds(33));
        assertThat(cache.lookup("Jitt0001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0001").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        injectedJitter.set(99L);
        cache.put(sampleSnapshot("Jitt0002"));
        advanceBy(Duration.ofSeconds(34));
        assertThat(cache.lookup("Jitt0002").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0002").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        injectedJitter.set(-3L);
        cache.put(sampleSnapshot("Jitt0003"));
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.lookup("Jitt0003").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0003").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        LocalRouteCache defaultJitterCache = new LocalRouteCache(props, new SimpleMeterRegistry(), fakeTicker);
        defaultJitterCache.put(sampleSnapshot("Jitt0004"));
        advanceBy(Duration.ofSeconds(29));
        assertThat(defaultJitterCache.lookup("Jitt0004").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(6));
        assertThat(defaultJitterCache.lookup("Jitt0004").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
    }

    @Test
    void preservesPurePhysicalTtlWhenLogicalExpirationIsDisabled() {
        L1RouteCacheProperties legacyProps = new L1RouteCacheProperties(true, 100, 30, false, 300, 5, 4, 256);
        assertThat(legacyProps.physicalTtlSeconds()).isEqualTo(30L);
        LocalRouteCache cache = new LocalRouteCache(legacyProps, meterRegistry, fakeTicker, max -> 5L);

        cache.put(sampleSnapshot("Ttl00001"));
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.lookup("Ttl00001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Ttl00001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(requestCount("stale_hit")).isZero();
    }

    @Test
    void hardEvictsStaleAndFreshEntriesOnEvictAndEvictAll() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        cache.put(sampleSnapshot("Stale001"));
        cache.put(sampleSnapshot("Stale002"));
        cache.put(sampleSnapshot("Stale003"));

        advanceBy(Duration.ofSeconds(60));
        assertThat(cache.lookup("Stale001").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        cache.evict(null);
        cache.evict("   ");
        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));
        assertThat(evictRequestCount("success")).isZero();

        cache.evict("Stale001");
        cache.evictAll(Arrays.asList("Stale002", null, "Stale002", "  "));
        cache.cleanUp();

        assertThat(cache.lookup("Stale001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Stale002").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Stale003").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
        assertThat(evictRequestCount("success")).isEqualTo(2.0);
    }

    @Test
    void guardsBackfillWithStripedInvalidationGenerationsWithoutCrossStripeStarvation() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        String codeA = "StripeA1";
        String codeB = "StripeA2";
        assertThat(LocalRouteCache.stripeIndex(codeA)).isNotEqualTo(LocalRouteCache.stripeIndex(codeB));

        long genA = cache.currentInvalidationGeneration(codeA);
        long genB = cache.currentInvalidationGeneration(codeB);
        assertThat(genA).isZero();
        assertThat(genB).isZero();

        // Unchanged generation allows backfill
        assertThat(cache.putIfUnchanged(sampleSnapshot(codeA), genA)).isTrue();
        assertThat(cache.lookup(codeA).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(backfillSkippedCount()).isZero();

        // Evicting codeA advances only codeA's stripe and blocks stale backfill for codeA
        long preEvictGenA = cache.currentInvalidationGeneration(codeA);
        long preEvictGenB = cache.currentInvalidationGeneration(codeB);
        cache.evict(codeA);

        assertThat(cache.currentInvalidationGeneration(codeA)).isEqualTo(preEvictGenA + 1L);
        assertThat(cache.currentInvalidationGeneration(codeB)).isEqualTo(preEvictGenB);
        assertThat(cache.putIfUnchanged(sampleSnapshot(codeA), preEvictGenA)).isFalse();
        assertThat(cache.lookup(codeA).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);

        // Unrelated codeB on a different stripe still backfills cleanly
        assertThat(cache.putIfUnchanged(sampleSnapshot(codeB), preEvictGenB)).isTrue();
        assertThat(cache.lookup(codeB).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);

        // evictAll also advances the affected stripe generation
        long preBatchEvictGenB = cache.currentInvalidationGeneration(codeB);
        cache.evictAll(List.of(codeB));
        assertThat(cache.putIfUnchanged(sampleSnapshot(codeB), preBatchEvictGenB)).isFalse();
        assertThat(cache.lookup(codeB).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(2.0);

        // Null / blank / disabled inputs behave safely without incrementing skipped counter
        assertThat(cache.currentInvalidationGeneration(null)).isZero();
        assertThat(cache.currentInvalidationGeneration("   ")).isZero();
        assertThat(cache.putIfUnchanged(null, 0L)).isFalse();
        assertThat(cache.putIfUnchanged(sampleSnapshot("   "), 0L)).isFalse();
        assertThat(backfillSkippedCount()).isEqualTo(2.0);

        LocalRouteCache disabledCache = new LocalRouteCache(
                new L1RouteCacheProperties(false, 100, 30),
                new SimpleMeterRegistry(),
                fakeTicker,
                max -> 0L
        );
        assertThat(disabledCache.currentInvalidationGeneration(codeA)).isZero();
        assertThat(disabledCache.putIfUnchanged(sampleSnapshot(codeA), 0L)).isFalse();
    }

    @Test
    void enforcesMaxSizeBoundAndEvictsExcessEntriesOnCleanUp() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 3, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        for (int i = 1; i <= 10; i++) {
            cache.put(sampleSnapshot(String.format("Cap%05d", i)));
        }
        cache.cleanUp();
        assertThat(cacheSize()).isLessThanOrEqualTo(3.0);
    }

    @Test
    void rejectsInvalidL1CachePropertiesAndLookupResults() {
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 0, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, -1, 5, 4, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, -1, 4, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, 5, 0, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, 5, 4, 0))
                .isInstanceOf(IllegalArgumentException.class);

        RouteSnapshot snapshot = sampleSnapshot("Valid001");
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(null, snapshot))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.FRESH_HIT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.STALE_HIT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.MISS, snapshot))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.BYPASS, snapshot))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void advanceBy(Duration duration) {
        currentNanos.addAndGet(duration.toNanos());
    }

    private double requestCount(String result) {
        return meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double evictRequestCount(String result) {
        return meterRegistry.get(LocalRouteCache.EVICT_REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double backfillSkippedCount() {
        return meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC)
                .counter()
                .count();
    }

    private double cacheSize() {
        return meterRegistry.get(LocalRouteCache.SIZE_METRIC)
                .gauge()
                .value();
    }

    private static RouteSnapshot sampleSnapshot(String shortCode) {
        return new RouteSnapshot(
                shortCode,
                "https://example.com/landing?utm_source=wechat",
                ShortLinkStatus.ACTIVE,
                null,
                LocalDateTime.of(2026, 6, 1, 0, 0, 0),
                LocalDateTime.of(2026, 6, 30, 23, 59, 59),
                "MARKETING",
                "10"
        );
    }
}
