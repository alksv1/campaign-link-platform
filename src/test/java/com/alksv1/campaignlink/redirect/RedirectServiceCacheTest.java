package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedirectServiceCacheTest {

    private static final LocalDateTime FIXED_NOW = RedirectServiceTestSupport.DEFAULT_NOW;
    private static final Clock FIXED_CLOCK = RedirectServiceTestSupport.DEFAULT_CLOCK;

    @Mock
    private ShortLinkCoreService shortLinkCoreService;

    @Mock
    private LocalRouteCache localRouteCache;

    @Mock
    private RouteBloomFilter routeBloomFilter;

    @Mock
    private RedisRouteCache redisRouteCache;

    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;
    private RouteSingleflight singleflight;
    private RouteDbBacksourceLimiter dbBacksourceLimiter;
    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                FIXED_CLOCK
        );
        singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        dbBacksourceLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        lenient().when(routeBloomFilter.mightContain(anyString())).thenReturn(true);
        redirectService = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(localRouteCache)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();
    }

    @Test
    void servesActiveRedirectFromL1CacheWithZeroRedisAndZeroDatabaseCalls() {
        RouteSnapshot cached = sampleSnapshot("L1Hit001", ShortLinkStatus.ACTIVE, null);
        when(localRouteCache.lookup("L1Hit001")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));

        RedirectTarget target = redirectService.resolve("L1Hit001");

        assertThat(target).isEqualTo(new RedirectTarget(
                "L1Hit001", "https://example.com/target/L1Hit001", "MARKETING", "10"
        ));
        verifyNoInteractions(routeBloomFilter, redisRouteCache, shortLinkCoreService);
        verify(localRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "        ", "short", "AbCd123", "AbCd12345", "zzMiss000001", "bad!code",
            "Ab_d1234", "Ab中d1234", "AbCd123４", " AbCd123", "AbCd123 ", "Ab Cd123", "Trim0001 "
    })
    void rejectsMalformedShortCodeBeforeAnyLookup(String shortCode) {
        assertThatThrownBy(() -> redirectService.resolve(shortCode))
                .isInstanceOf(ShortLinkNotFoundException.class);

        verifyNoInteractions(localRouteCache, routeBloomFilter, redisRouteCache, shortLinkCoreService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MissBl01", "zz000001", "00000000", "AZaz09Zz"})
    void rejectsMissingShortCodeImmediatelyAtBloomFilterWithZeroDownstreamCalls(String shortCode) {
        when(localRouteCache.lookup(shortCode)).thenReturn(LocalRouteCache.LookupResult.miss());
        when(routeBloomFilter.mightContain(shortCode)).thenReturn(false);

        assertThatThrownBy(() -> redirectService.resolve(shortCode))
                .isInstanceOf(ShortLinkNotFoundException.class)
                .hasMessageContaining(shortCode);

        InOrder order = inOrder(localRouteCache, routeBloomFilter);
        order.verify(localRouteCache).lookup(shortCode);
        order.verify(routeBloomFilter).mightContain(shortCode);
        verifyNoInteractions(redisRouteCache, shortLinkCoreService);
    }

    @ParameterizedTest
    @CsvSource({
            "DISABLED, TRACKING_LINK_NOT_ACTIVE",
            "DISABLED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void validatesLinkStatusInMemoryOnL1Hit(ShortLinkStatus status, String expectedCode) {
        RouteSnapshot cached = sampleSnapshot("L1Link01", status, expectedCode);
        when(localRouteCache.lookup("L1Link01")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));

        assertThatThrownBy(() -> redirectService.resolve("L1Link01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(routeBloomFilter, redisRouteCache, shortLinkCoreService);
    }

    @Test
    void loadsFromL2OnL1MissAndBackfillsL1WithoutQueryingDatabase() {
        RouteSnapshot fromL2 = sampleSnapshot("L2Hit001", ShortLinkStatus.ACTIVE, null);
        when(localRouteCache.lookup("L2Hit001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("L2Hit001")).thenReturn(Optional.of(fromL2));

        RedirectTarget target = redirectService.resolve("L2Hit001");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/target/L2Hit001");
        verify(localRouteCache).putIfUnchanged(fromL2, 0L);
        verify(redisRouteCache, never()).currentInvalidationVersion(anyString());
        verifyNoInteractions(shortLinkCoreService);
    }

    @Test
    void loadsFromDatabaseOnL1AndL2MissAndPopulatesBothCaches() {
        ShortLink fromDb = sampleShortLink("DbHit001", ShortLinkStatus.ACTIVE, null);
        RouteSnapshot expectedSnapshot = RouteSnapshot.from(fromDb);
        when(localRouteCache.lookup("DbHit001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("DbHit001")).thenReturn(Optional.empty());
        when(shortLinkCoreService.findByShortCode("DbHit001")).thenReturn(Optional.of(fromDb));

        RedirectTarget target = redirectService.resolve("DbHit001");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/target/DbHit001");
        InOrder order = inOrder(localRouteCache, redisRouteCache, shortLinkCoreService);
        order.verify(localRouteCache).currentInvalidationGeneration("DbHit001");
        order.verify(redisRouteCache).get("DbHit001");
        order.verify(redisRouteCache).currentInvalidationVersion("DbHit001");
        order.verify(shortLinkCoreService).findByShortCode("DbHit001");
        order.verify(redisRouteCache).putIfUnchanged(expectedSnapshot, 0L);
        order.verify(localRouteCache).putIfUnchanged(expectedSnapshot, 0L);
    }

    @Test
    void skipsL1BackfillWhenEvictionRacesWithL2HitOrWhenL2DetectsCrossInstanceInvalidation() {
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                meterRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedirectService service = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(realL1)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .l1RefreshExecutor(Runnable::run)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        // 1. L2 hit races with local L1 eviction -> skips L1 write without extra Redis version lookup
        RouteSnapshot l2Snapshot = sampleSnapshot("RaceL201", ShortLinkStatus.ACTIVE, null);
        when(redisRouteCache.get("RaceL201")).thenAnswer(inv -> {
            realL1.evict("RaceL201");
            return Optional.of(l2Snapshot);
        });
        assertThat(service.resolve("RaceL201").targetUrl()).isEqualTo("https://example.com/target/RaceL201");
        assertThat(realL1.lookup("RaceL201").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        verify(redisRouteCache, never()).currentInvalidationVersion("RaceL201");
        assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

        // 2. DB miss where Redis conditional put detects cross-instance invalidation -> skips L1 too
        ShortLink staleDbLink = sampleShortLink("CrossI01", ShortLinkStatus.ACTIVE, null);
        RouteSnapshot staleDb = RouteSnapshot.from(staleDbLink);
        when(redisRouteCache.get("CrossI01")).thenReturn(Optional.empty());
        when(redisRouteCache.currentInvalidationVersion("CrossI01")).thenReturn(0L);
        when(shortLinkCoreService.findByShortCode("CrossI01")).thenReturn(Optional.of(staleDbLink));
        when(redisRouteCache.putIfUnchanged(staleDb, 0L))
                .thenReturn(RedisRouteCache.BackfillStatus.SKIPPED_STALE);

        assertThat(service.resolve("CrossI01").targetUrl()).isEqualTo("https://example.com/target/CrossI01");
        assertThat(realL1.lookup("CrossI01").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
    }

    @Test
    void cachesBlockedShortLinkSnapshotInL2AndL1AndServesSubsequent410WithoutQueryingDb() {
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                meterRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedirectService service = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(realL1)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .l1RefreshExecutor(Runnable::run)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        ShortLink blockedDbLink = sampleShortLink("Blk00001", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED");
        RouteSnapshot blockedDb = RouteSnapshot.from(blockedDbLink);
        when(redisRouteCache.get("Blk00001")).thenReturn(Optional.empty());
        when(shortLinkCoreService.findByShortCode("Blk00001")).thenReturn(Optional.of(blockedDbLink));

        // 1st call backsources once, caches BLOCKED in L2 and L1, and returns 410 CAMPAIGN_BLOCKED
        assertThatThrownBy(() -> service.resolve("Blk00001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));

        verify(redisRouteCache).putIfUnchanged(blockedDb, 0L);
        assertThat(realL1.lookup("Blk00001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(realL1.lookup("Blk00001").snapshot().status()).isEqualTo(ShortLinkStatus.BLOCKED);

        // Subsequent calls hit L1 directly with zero additional Redis or MySQL queries
        assertThatThrownBy(() -> service.resolve("Blk00001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));
        verify(redisRouteCache, times(1)).get("Blk00001");
        verify(shortLinkCoreService, times(1)).findByShortCode("Blk00001");
    }

    @Test
    void overwritesStaleActiveL1EntryWithBlockedSnapshotOnBackgroundRefreshSoNextRequestReturns410() {
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                meterRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedirectService service = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(realL1)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .l1RefreshExecutor(Runnable::run)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        // 1. Stale ACTIVE in real L1, background refresh reads BLOCKED from DB -> overwrites L1 and caches in L2
        ShortLink blockedDbLink = sampleShortLink("BlkRef01", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED");
        RouteSnapshot blockedDb = RouteSnapshot.from(blockedDbLink);
        realL1.put(sampleSnapshot("BlkRef01", ShortLinkStatus.ACTIVE, null));
        tickerNanos.addAndGet(Duration.ofSeconds(45).toNanos());
        when(redisRouteCache.get("BlkRef01")).thenReturn(Optional.empty());
        when(shortLinkCoreService.findByShortCode("BlkRef01")).thenReturn(Optional.of(blockedDbLink));

        RedirectTarget staleTarget = service.resolve("BlkRef01");
        assertThat(staleTarget.targetUrl()).isEqualTo("https://example.com/target/BlkRef01");
        verify(redisRouteCache).putIfUnchanged(blockedDb, 0L);
        assertThat(realL1.lookup("BlkRef01").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(realL1.lookup("BlkRef01").snapshot().status()).isEqualTo(ShortLinkStatus.BLOCKED);
        assertThat(refreshMetric("success")).isEqualTo(1.0);

        // Subsequent request hits L1 BLOCKED directly -> 410 CAMPAIGN_BLOCKED without querying DB again
        assertThatThrownBy(() -> service.resolve("BlkRef01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));
        verify(shortLinkCoreService, times(1)).findByShortCode("BlkRef01");

        // 2. Stale ACTIVE in real L1, L2 returns BLOCKED -> overwrites L1 with BLOCKED snapshot
        RouteSnapshot blockedL2 = sampleSnapshot("BlkRef02", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED");
        realL1.put(sampleSnapshot("BlkRef02", ShortLinkStatus.ACTIVE, null));
        tickerNanos.addAndGet(Duration.ofSeconds(45).toNanos());
        when(redisRouteCache.get("BlkRef02")).thenReturn(Optional.of(blockedL2));

        service.resolve("BlkRef02");
        assertThat(realL1.lookup("BlkRef02").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(realL1.lookup("BlkRef02").snapshot().status()).isEqualTo(ShortLinkStatus.BLOCKED);
        assertThat(refreshMetric("success")).isEqualTo(2.0);
        assertThatThrownBy(() -> service.resolve("BlkRef02"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));
    }

    @Test
    void servesStaleHitDuringRedisCircuitOpenWithoutTriggeringRefreshOrTouchingDb() {
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                meterRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(60), 1),
                meterRegistry,
                FIXED_CLOCK
        );
        openBreaker.tryAcquirePermission();
        openBreaker.onFailure();
        assertThat(openBreaker.isOpen()).isTrue();

        RedirectService service = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(realL1)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(openBreaker)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        RouteSnapshot active = sampleSnapshot("Stale001", ShortLinkStatus.ACTIVE, null);
        realL1.put(active);
        tickerNanos.addAndGet(Duration.ofSeconds(45).toNanos());

        RedirectTarget target = service.resolve("Stale001");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/target/Stale001");
        verifyNoInteractions(redisRouteCache, shortLinkCoreService);
        assertThat(refreshMetric("skipped_circuit_open")).isEqualTo(1.0);
    }

    @Test
    void handlesStaleBackgroundRefreshOutcomesSuccessCoalescedEvictedRejectedAndFailed() throws Exception {
        RouteSnapshot stale = sampleSnapshot("Ref00001", ShortLinkStatus.ACTIVE, null);
        RouteSnapshot fresh = new RouteSnapshot(
                "Ref00001", "https://example.com/target/Ref00001-v2",
                ShortLinkStatus.ACTIVE, null, FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1), "MARKETING", "10"
        );
        when(localRouteCache.lookup("Ref00001")).thenReturn(LocalRouteCache.LookupResult.staleHit(stale));
        when(redisRouteCache.get("Ref00001")).thenReturn(Optional.of(fresh));

        // 1. Synchronous executor -> refresh succeeds
        RedirectTarget immediate = redirectService.resolve("Ref00001");
        assertThat(immediate.targetUrl()).isEqualTo("https://example.com/target/Ref00001");
        verify(localRouteCache).putIfUnchanged(fresh, 0L);
        assertThat(refreshMetric("success")).isEqualTo(1.0);

        // 2. Rejected executor -> rejected_queue_full counter increments, 302 still returned
        Executor rejectingExecutor = cmd -> {
            throw new RejectedExecutionException("queue full");
        };
        RedirectService rejectingService = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(localRouteCache)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(dbBacksourceLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .l1RefreshExecutor(rejectingExecutor)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();
        assertThat(rejectingService.resolve("Ref00001").targetUrl()).isEqualTo("https://example.com/target/Ref00001");
        assertThat(refreshMetric("rejected_queue_full")).isEqualTo(1.0);

        // 3. Background refresh sees 404 -> evicts ghost stale entry from L1
        when(localRouteCache.lookup("Ghost001"))
                .thenReturn(LocalRouteCache.LookupResult.staleHit(sampleSnapshot("Ghost001", ShortLinkStatus.ACTIVE, null)));
        when(redisRouteCache.get("Ghost001")).thenReturn(Optional.empty());
        when(shortLinkCoreService.findByShortCode("Ghost001")).thenReturn(Optional.empty());
        assertThat(redirectService.resolve("Ghost001").shortCode()).isEqualTo("Ghost001");
        verify(localRouteCache).evict("Ghost001");
        assertThat(refreshMetric("evicted")).isEqualTo(1.0);

        // 4. Concurrent stale hits coalesce in-flight background refreshes
        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        ExecutorService bgPool = Executors.newSingleThreadExecutor();
        try {
            when(localRouteCache.lookup("Coal0001"))
                    .thenReturn(LocalRouteCache.LookupResult.staleHit(sampleSnapshot("Coal0001", ShortLinkStatus.ACTIVE, null)));
            when(redisRouteCache.get("Coal0001")).thenAnswer(inv -> {
                taskStarted.countDown();
                allowFinish.await(5, TimeUnit.SECONDS);
                return Optional.of(sampleSnapshot("Coal0001", ShortLinkStatus.ACTIVE, null));
            });
            RedirectService asyncService = RedirectServiceTestSupport.builder()
                    .shortLinkCoreService(shortLinkCoreService)
                    .localRouteCache(localRouteCache)
                    .routeBloomFilter(routeBloomFilter)
                    .redisRouteCache(redisRouteCache)
                    .routeSingleflight(singleflight)
                    .routeDbBacksourceLimiter(dbBacksourceLimiter)
                    .redisCircuitBreaker(circuitBreaker)
                    .l1RefreshExecutor(bgPool)
                    .meterRegistry(meterRegistry)
                    .clock(FIXED_CLOCK)
                    .build();

            asyncService.resolve("Coal0001");
            assertThat(taskStarted.await(5, TimeUnit.SECONDS)).isTrue();
            asyncService.resolve("Coal0001");
            assertThat(refreshMetric("coalesced")).isEqualTo(1.0);
            allowFinish.countDown();
            bgPool.submit(() -> {}).get(5, TimeUnit.SECONDS);
        } finally {
            bgPool.shutdownNow();
        }
    }

    @Test
    void coalescesConcurrentMissesViaSingleflightAndEnforcesDbBacksourceLimit() throws Exception {
        AtomicInteger dbCalls = new AtomicInteger(0);
        CountDownLatch inDb = new CountDownLatch(1);
        CountDownLatch releaseDb = new CountDownLatch(1);
        ShortLink dbLink = sampleShortLink("SfHot001", ShortLinkStatus.ACTIVE, null);

        when(localRouteCache.lookup("SfHot001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("SfHot001")).thenReturn(Optional.empty());
        when(shortLinkCoreService.findByShortCode("SfHot001")).thenAnswer(inv -> {
            dbCalls.incrementAndGet();
            inDb.countDown();
            releaseDb.await(5, TimeUnit.SECONDS);
            return Optional.of(dbLink);
        });

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<RedirectTarget>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> redirectService.resolve("SfHot001")));
            }
            assertThat(inDb.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced")
                    .counter()
                    .count() < 7.0 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            releaseDb.countDown();
            for (Future<RedirectTarget> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/target/SfHot001");
            }
            assertThat(dbCalls.get()).isEqualTo(1);
            verify(shortLinkCoreService, times(1)).findByShortCode("SfHot001");
        } finally {
            pool.shutdownNow();
        }

        // Verify 503 overload propagation when DB semaphore rejects
        RouteDbBacksourceLimiter overloadedLimiter = mock(RouteDbBacksourceLimiter.class);
        when(overloadedLimiter.execute(anyString(), any()))
                .thenThrow(new RouteBacksourceOverloadedException("Busy0001", 1));
        when(localRouteCache.lookup("Busy0001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("Busy0001")).thenReturn(Optional.empty());

        RedirectService limitedService = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(shortLinkCoreService)
                .localRouteCache(localRouteCache)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(singleflight)
                .routeDbBacksourceLimiter(overloadedLimiter)
                .redisCircuitBreaker(circuitBreaker)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        assertThatThrownBy(() -> limitedService.resolve("Busy0001"))
                .isInstanceOf(RouteBacksourceOverloadedException.class);
    }

    private double refreshMetric(String result) {
        return meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, result)
                .counter()
                .count();
    }

    private static ShortLink sampleShortLink(String shortCode, ShortLinkStatus status, String statusReason) {
        ShortLink link = new ShortLink();
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/target/" + shortCode);
        link.setStatus(status);
        link.setStatusReason(statusReason);
        link.setValidFrom(FIXED_NOW.minusHours(1));
        link.setValidUntil(FIXED_NOW.plusHours(1));
        link.setAppId("campaign-link");
        link.setBizType("MARKETING");
        link.setBizId("10");
        return link;
    }

    private static RouteSnapshot sampleSnapshot(String shortCode, ShortLinkStatus status, String statusReason) {
        return new RouteSnapshot(
                shortCode,
                "https://example.com/target/" + shortCode,
                status,
                statusReason,
                FIXED_NOW.minusHours(1),
                FIXED_NOW.plusHours(1),
                "MARKETING",
                "10"
        );
    }
}
