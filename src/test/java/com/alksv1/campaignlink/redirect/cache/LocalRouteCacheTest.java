package com.alksv1.campaignlink.redirect.cache;

import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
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
        LocalRouteCache cache = new LocalRouteCache(disabledProps, meterRegistry, fakeTicker);

        assertThat(putCurrent(cache, sampleSnapshot("AbCd1234"))).isFalse();
        assertThat(cache.get("AbCd1234")).isEmpty();
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234", "EfGh5678"));
        cache.cleanUp();

        assertThat(requestCount("bypass")).isEqualTo(1.0);
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(evictRequestCount("bypass")).isEqualTo(2.0);
        assertThat(evictRequestCount("success")).isZero();
        assertThat(backfillSkippedCount()).isZero();
        assertThat(cacheSize()).isZero();
    }

    @Test
    void skipsMetricsWhenGetReceivesNullOrBlankShortCode() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        assertThat(cache.get(null)).isEmpty();
        assertThat(cache.get("")).isEmpty();
        assertThat(cache.get("   ")).isEmpty();

        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(requestCount("bypass")).isZero();
        assertThat(cacheSize()).isZero();
    }

    @Test
    void recordsHitAndMissMetricsAndTracksEstimatedSizeGauge() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        assertThat(cache.get("Miss0001")).isEmpty();
        assertThat(cache.get(null)).isEmpty();
        assertThat(cache.get("")).isEmpty();
        assertThat(cache.get("   ")).isEmpty();

        assertThat(putCurrent(cache, null)).isFalse();
        assertThat(putCurrent(cache, sampleSnapshot("   "))).isFalse();

        RouteSnapshot snapshot = sampleSnapshot("Hit00001");
        assertThat(putCurrent(cache, snapshot)).isTrue();
        cache.cleanUp();

        Optional<RouteSnapshot> cached = cache.get("Hit00001");
        assertThat(cached).contains(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(requestCount("bypass")).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void expiresEntriesAfterConfiguredTtlUsingFakeTickerWithoutSleeping() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        RouteSnapshot snapshot = sampleSnapshot("Ttl00001");
        assertThat(putCurrent(cache, snapshot)).isTrue();

        // 29 秒时仍应命中 L1
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.get("Ttl00001")).contains(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);

        // 到达 30 秒写后过期阈值后立刻失效，触发 miss
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.get("Ttl00001")).isEmpty();
        cache.cleanUp();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void enforcesMaxSizeBoundAndEvictsExcessEntriesOnCleanUp() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 3, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        for (int i = 1; i <= 10; i++) {
            assertThat(putCurrent(cache, sampleSnapshot(String.format("Cap%05d", i)))).isTrue();
        }
        cache.cleanUp();

        assertThat(cacheSize()).isLessThanOrEqualTo(3.0);
        int remainingHits = 0;
        for (int i = 1; i <= 10; i++) {
            if (cache.get(String.format("Cap%05d", i)).isPresent()) {
                remainingHits++;
            }
        }
        assertThat(remainingHits).isLessThanOrEqualTo(3);
    }

    @Test
    void evictsSingleShortCodeAndSkipsNullOrBlankInput() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        assertThat(putCurrent(cache, sampleSnapshot("Evict001"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Keep0001"))).isTrue();

        cache.evict(null);
        cache.evict("");
        cache.evict("   ");
        assertThat(evictRequestCount("success")).isZero();

        cache.evict("Evict001");
        cache.cleanUp();

        assertThat(cache.get("Evict001")).isEmpty();
        assertThat(cache.get("Keep0001")).isPresent();
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(evictRequestCount("bypass")).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void evictAllDeduplicatesFiltersBlankValuesAndSkipsEmptyInput() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        assertThat(putCurrent(cache, sampleSnapshot("Code0001"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Code0002"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Code0003"))).isTrue();

        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));
        assertThat(evictRequestCount("success")).isZero();

        cache.evictAll(Arrays.asList("Code0001", null, "Code0002", "  ", "Code0001", ""));
        cache.cleanUp();

        assertThat(cache.get("Code0001")).isEmpty();
        assertThat(cache.get("Code0002")).isEmpty();
        assertThat(cache.get("Code0003")).isPresent();
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void putIfUnchangedWritesWhenGenerationMatchesAndIgnoresInvalidOrNoOpEvictions() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        long generation = cache.currentInvalidationGeneration();
        assertThat(cache.putIfUnchanged(null, generation)).isFalse();
        assertThat(cache.putIfUnchanged(sampleSnapshot("   "), generation)).isFalse();

        // 空值/空集合失效不会真正执行清理，也不应无故推进代次
        cache.evict(null);
        cache.evict("   ");
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "  "));
        assertThat(cache.currentInvalidationGeneration()).isEqualTo(generation);

        RouteSnapshot snapshot = sampleSnapshot("GenOk001");
        assertThat(cache.putIfUnchanged(snapshot, generation)).isTrue();
        cache.cleanUp();

        assertThat(cache.get("GenOk001")).contains(snapshot);
        assertThat(backfillSkippedCount()).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void putIfUnchangedSkipsStaleWriteAfterSingleEvict() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        long generationBeforeEvict = cache.currentInvalidationGeneration();
        cache.evict("Race0001");
        assertThat(cache.currentInvalidationGeneration()).isGreaterThan(generationBeforeEvict);

        boolean written = cache.putIfUnchanged(sampleSnapshot("Race0001"), generationBeforeEvict);
        cache.cleanUp();

        assertThat(written).isFalse();
        assertThat(cache.get("Race0001")).isEmpty();
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void putIfUnchangedSkipsStaleWriteAfterBatchEvictAll() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker);

        long generationBeforeEvict = cache.currentInvalidationGeneration();
        cache.evictAll(List.of("Batch001", "Batch002"));
        assertThat(cache.currentInvalidationGeneration()).isGreaterThan(generationBeforeEvict);

        boolean written = cache.putIfUnchanged(sampleSnapshot("Batch001"), generationBeforeEvict);
        cache.cleanUp();

        assertThat(written).isFalse();
        assertThat(cache.get("Batch001")).isEmpty();
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void rejectsInvalidL1CacheProperties() {
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 0, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, -100, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, -5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static boolean putCurrent(LocalRouteCache cache, RouteSnapshot snapshot) {
        return cache.putIfUnchanged(snapshot, cache.currentInvalidationGeneration());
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
                10L,
                20L,
                shortCode,
                "wechat",
                "https://example.com/landing?utm_source=wechat",
                "ACTIVE",
                "ACTIVE",
                LocalDateTime.of(2026, 6, 1, 0, 0, 0),
                LocalDateTime.of(2026, 6, 30, 23, 59, 59)
        );
    }
}
