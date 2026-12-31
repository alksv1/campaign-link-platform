package com.alksv1.campaignlink.redirect.cache;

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

        assertThat(cache.putIfUnchanged(sampleSnapshot("AbCd1234"), cache.currentInvalidationGeneration())).isFalse();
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
        assertThat(backfillSkippedCount()).isZero();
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
        assertThat(cache.lookup(null).optionalSnapshot()).isEmpty();
        assertThat(cache.lookup("").optionalSnapshot()).isEmpty();
        assertThat(cache.lookup("   ").optionalSnapshot()).isEmpty();

        assertThat(putCurrent(cache, null)).isFalse();
        assertThat(putCurrent(cache, sampleSnapshot("   "))).isFalse();

        RouteSnapshot snapshot = sampleSnapshot("Hit00001");
        assertThat(putCurrent(cache, snapshot)).isTrue();
        cache.cleanUp();

        LocalRouteCache.LookupResult cached = cache.lookup("Hit00001");
        assertThat(cached.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(cached.optionalSnapshot()).contains(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);
        assertThat(requestCount("stale_hit")).isZero();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(requestCount("bypass")).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void progressesDeterministicallyFromFreshHitToStaleHitToMissWithFakeTicker() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 5, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        RouteSnapshot snapshot = sampleSnapshot("Logic001");
        assertThat(putCurrent(cache, snapshot)).isTrue();

        // 29 秒时未达逻辑过期阈值，仍为 FRESH_HIT
        advanceBy(Duration.ofSeconds(29));
        LocalRouteCache.LookupResult fresh = cache.lookup("Logic001");
        assertThat(fresh.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(fresh.snapshot()).isEqualTo(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);
        assertThat(requestCount("stale_hit")).isZero();

        // 到达 30 秒逻辑过期阈值，但远早于 330 秒物理过期，返回 STALE_HIT
        advanceBy(Duration.ofSeconds(1));
        LocalRouteCache.LookupResult staleAtBoundary = cache.lookup("Logic001");
        assertThat(staleAtBoundary.status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
        assertThat(staleAtBoundary.snapshot()).isEqualTo(snapshot);
        assertThat(requestCount("stale_hit")).isEqualTo(1.0);

        // 329 秒时仍在物理 TTL 内，继续返回 STALE_HIT
        advanceBy(Duration.ofSeconds(299));
        LocalRouteCache.LookupResult staleNearPhysicalEnd = cache.lookup("Logic001");
        assertThat(staleNearPhysicalEnd.status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
        assertThat(staleNearPhysicalEnd.snapshot()).isEqualTo(snapshot);
        assertThat(requestCount("stale_hit")).isEqualTo(2.0);

        // 到达 330 秒（ttlSeconds + staleTtlSeconds）后被 Caffeine 物理驱逐，返回 MISS
        advanceBy(Duration.ofSeconds(1));
        LocalRouteCache.LookupResult expired = cache.lookup("Logic001");
        assertThat(expired.status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(expired.optionalSnapshot()).isEmpty();
        cache.cleanUp();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void offsetsLogicalExpirationDeterministicallyWithInjectedJitterAndClampsOutOfRangeValues() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 5, 4, 256);
        AtomicLong injectedJitter = new AtomicLong(4L);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> injectedJitter.get());

        RouteSnapshot jittered = sampleSnapshot("Jitt0001");
        assertThat(putCurrent(cache, jittered)).isTrue();

        // 30s + 4s 抖动 = 34s：33s 时仍为 FRESH_HIT，34s 时进入 STALE_HIT
        advanceBy(Duration.ofSeconds(33));
        assertThat(cache.lookup("Jitt0001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0001").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 超出上限的抖动值会被钳制到 maxJitterSeconds=5（30s + 5s = 35s）
        injectedJitter.set(99L);
        RouteSnapshot clampedHigh = sampleSnapshot("Jitt0002");
        assertThat(putCurrent(cache, clampedHigh)).isTrue();
        advanceBy(Duration.ofSeconds(34));
        assertThat(cache.lookup("Jitt0002").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0002").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 负抖动值会被钳制到 0（纯 30s）
        injectedJitter.set(-3L);
        RouteSnapshot clampedLow = sampleSnapshot("Jitt0003");
        assertThat(putCurrent(cache, clampedLow)).isTrue();
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.lookup("Jitt0003").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("Jitt0003").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 使用默认随机抖动提供器（3 参构造）：29s 必为 FRESH_HIT，35s（ttl + maxJitter）必为 STALE_HIT
        LocalRouteCache defaultJitterCache = new LocalRouteCache(props, new SimpleMeterRegistry(), fakeTicker);
        RouteSnapshot defaultJittered = sampleSnapshot("Jitt0004");
        assertThat(putCurrent(defaultJitterCache, defaultJittered)).isTrue();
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

        RouteSnapshot snapshot = sampleSnapshot("Ttl00001");
        assertThat(putCurrent(cache, snapshot)).isTrue();

        // 29 秒时仍应 FRESH_HIT
        advanceBy(Duration.ofSeconds(29));
        LocalRouteCache.LookupResult hit = cache.lookup("Ttl00001");
        assertThat(hit.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(hit.snapshot()).isEqualTo(snapshot);
        assertThat(requestCount("hit")).isEqualTo(1.0);

        // 到达 30 秒写后过期阈值后立刻物理失效返回 MISS，绝不产生 STALE_HIT
        advanceBy(Duration.ofSeconds(1));
        LocalRouteCache.LookupResult miss = cache.lookup("Ttl00001");
        assertThat(miss.status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(miss.optionalSnapshot()).isEmpty();
        cache.cleanUp();
        assertThat(requestCount("stale_hit")).isZero();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void hardEvictsStaleEntriesOnEvictAndEvictAllSoInvalidatedRoutesAreNeverServedStale() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        assertThat(putCurrent(cache, sampleSnapshot("Stale001"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Stale002"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Stale003"))).isTrue();

        // 推进进入逻辑过期陈旧窗口（60s）
        advanceBy(Duration.ofSeconds(60));
        assertThat(cache.lookup("Stale001").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);
        assertThat(cache.lookup("Stale002").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 在途异步刷新在失效前采样代次
        long genBeforeEvict = cache.currentInvalidationGeneration();

        // 单删与批量删都必须硬删除陈旧条目，后续查询立即 MISS 而非 STALE_HIT
        cache.evict("Stale001");
        cache.evictAll(List.of("Stale002"));
        cache.cleanUp();

        assertThat(cache.lookup("Stale001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Stale002").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Stale003").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 并发异步刷新携带失效前代次尝试写回，必须被拒绝并记录跳过指标
        assertThat(cache.putIfUnchanged(sampleSnapshot("Stale001"), genBeforeEvict)).isFalse();
        assertThat(cache.putIfUnchanged(sampleSnapshot("Stale002"), genBeforeEvict)).isFalse();
        assertThat(cache.lookup("Stale001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Stale002").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(2.0);
    }

    @Test
    void enforcesMaxSizeBoundAndEvictsExcessEntriesOnCleanUp() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 3, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        for (int i = 1; i <= 10; i++) {
            assertThat(putCurrent(cache, sampleSnapshot(String.format("Cap%05d", i)))).isTrue();
        }
        cache.cleanUp();

        assertThat(cacheSize()).isLessThanOrEqualTo(3.0);
        int remainingHits = 0;
        for (int i = 1; i <= 10; i++) {
            if (cache.lookup(String.format("Cap%05d", i)).optionalSnapshot().isPresent()) {
                remainingHits++;
            }
        }
        assertThat(remainingHits).isLessThanOrEqualTo(3);
    }

    @Test
    void evictsSingleShortCodeAndSkipsNullOrBlankInput() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        assertThat(putCurrent(cache, sampleSnapshot("Evict001"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Keep0001"))).isTrue();

        cache.evict(null);
        cache.evict("");
        cache.evict("   ");
        assertThat(evictRequestCount("success")).isZero();

        cache.evict("Evict001");
        cache.cleanUp();

        assertThat(cache.lookup("Evict001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Keep0001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(evictRequestCount("bypass")).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void evictAllDeduplicatesFiltersBlankValuesAndSkipsEmptyInput() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        assertThat(putCurrent(cache, sampleSnapshot("Code0001"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Code0002"))).isTrue();
        assertThat(putCurrent(cache, sampleSnapshot("Code0003"))).isTrue();

        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));
        assertThat(evictRequestCount("success")).isZero();

        cache.evictAll(Arrays.asList("Code0001", null, "Code0002", "  ", "Code0001", ""));
        cache.cleanUp();

        assertThat(cache.lookup("Code0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Code0002").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("Code0003").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void putIfUnchangedWritesWhenGenerationMatchesAndIgnoresInvalidOrNoOpEvictions() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        long generation = cache.currentInvalidationGeneration();
        assertThat(cache.putIfUnchanged(null, generation)).isFalse();
        assertThat(cache.putIfUnchanged(sampleSnapshot(null), generation)).isFalse();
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

        assertThat(cache.lookup("GenOk001")).isEqualTo(LocalRouteCache.LookupResult.freshHit(snapshot));
        assertThat(backfillSkippedCount()).isZero();
        assertThat(cacheSize()).isEqualTo(1.0);
    }

    @Test
    void putIfUnchangedSkipsStaleWriteAfterSingleEvict() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        long generationBeforeEvict = cache.currentInvalidationGeneration();
        cache.evict("Race0001");
        assertThat(cache.currentInvalidationGeneration()).isGreaterThan(generationBeforeEvict);

        boolean written = cache.putIfUnchanged(sampleSnapshot("Race0001"), generationBeforeEvict);
        cache.cleanUp();

        assertThat(written).isFalse();
        assertThat(cache.lookup("Race0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void putIfUnchangedSkipsStaleWriteAfterBatchEvictAll() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> 0L);

        long generationBeforeEvict = cache.currentInvalidationGeneration();
        cache.evictAll(List.of("Batch001", "Batch002"));
        assertThat(cache.currentInvalidationGeneration()).isGreaterThan(generationBeforeEvict);

        boolean written = cache.putIfUnchanged(sampleSnapshot("Batch001"), generationBeforeEvict);
        cache.cleanUp();

        assertThat(written).isFalse();
        assertThat(cache.lookup("Batch001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
        assertThat(cacheSize()).isZero();
    }

    @Test
    void extendsFreshHitWindowForHotKeyOverrideClampsToPhysicalTtlAndPreservesHardEviction() {
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 30, true, 300, 5, 4, 256);
        AtomicLong injectedJitter = new AtomicLong(0L);
        LocalRouteCache cache = new LocalRouteCache(props, meterRegistry, fakeTicker, max -> injectedJitter.get());

        // 1. 热点覆盖逻辑 TTL=120s（jitter=0）：60s、119s 时均为 FRESH_HIT，120s 后进入 STALE_HIT
        RouteSnapshot hotSnapshot = sampleSnapshot("HotTtl01");
        assertThat(cache.putIfUnchanged(hotSnapshot, cache.currentInvalidationGeneration(), 120L)).isTrue();

        advanceBy(Duration.ofSeconds(60));
        assertThat(cache.lookup("HotTtl01").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(59));
        assertThat(cache.lookup("HotTtl01").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("HotTtl01").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 2. 热点覆盖 + jitter 均被钳制在物理 TTL（330s）以内，不会超过物理窗口
        injectedJitter.set(4L);
        RouteSnapshot clampedHot = sampleSnapshot("HotTtl02");
        assertThat(cache.putIfUnchanged(clampedHot, cache.currentInvalidationGeneration(), 500L)).isTrue();
        advanceBy(Duration.ofSeconds(329));
        assertThat(cache.lookup("HotTtl02").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("HotTtl02").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        // 3. 覆盖值不大于默认 ttlSeconds 时退回常规 30s + jitter
        injectedJitter.set(0L);
        RouteSnapshot smallerOverride = sampleSnapshot("HotTtl03");
        assertThat(cache.putIfUnchanged(smallerOverride, cache.currentInvalidationGeneration(), 15L)).isTrue();
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.lookup("HotTtl03").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("HotTtl03").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // 4. 显式写失效（evict）必须立刻硬删除 HOT_L1 条目，并拒绝持有旧代次的并发回填
        RouteSnapshot evictableHot = sampleSnapshot("HotTtl04");
        long genBefore = cache.currentInvalidationGeneration();
        assertThat(cache.putIfUnchanged(evictableHot, genBefore, 120L)).isTrue();
        assertThat(cache.lookup("HotTtl04").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        cache.evict("HotTtl04");
        cache.cleanUp();
        assertThat(cache.lookup("HotTtl04").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.putIfUnchanged(evictableHot, genBefore, 120L)).isFalse();
        assertThat(cache.lookup("HotTtl04").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
    }

    @Test
    void ignoresHotKeyLogicalTtlOverrideWhenLogicalExpirationIsDisabled() {
        L1RouteCacheProperties legacyProps = new L1RouteCacheProperties(true, 100, 30, false, 300, 5, 4, 256);
        LocalRouteCache cache = new LocalRouteCache(legacyProps, meterRegistry, fakeTicker, max -> 0L);

        assertThat(cache.putIfUnchanged(sampleSnapshot("NoLogH01"), cache.currentInvalidationGeneration(), 120L)).isTrue();
        advanceBy(Duration.ofSeconds(29));
        assertThat(cache.lookup("NoLogH01").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        advanceBy(Duration.ofSeconds(1));
        assertThat(cache.lookup("NoLogH01").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
    }

    @Test
    void rejectsInvalidL1CachePropertiesAndLookupResults() {
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 0, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, -100, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, -5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, -1, 5, 4, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, -1, 4, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, 5, 0, 256))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10000, 30, true, 300, 5, 4, 0))
                .isInstanceOf(IllegalArgumentException.class);

        L1RouteCacheProperties minValid = new L1RouteCacheProperties(true, 1, 1, true, 0, 0, 1, 1);
        assertThat(minValid.physicalTtlSeconds()).isEqualTo(1L);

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
