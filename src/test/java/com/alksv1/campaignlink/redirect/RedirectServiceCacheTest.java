package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.DistributedLockProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationListener;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Mock
    private RouteSnapshotMapper routeSnapshotMapper;

    @Mock
    private LocalRouteCache localRouteCache;

    @Mock
    private RouteBloomFilter routeBloomFilter;

    @Mock
    private RedisRouteCache redisRouteCache;

    @Mock
    private RouteDistributedLock routeDistributedLock;

    @Mock
    private RouteDbBacksourceLimiter routeDbBacksourceLimiter;

    private SimpleMeterRegistry sharedMeterRegistry;
    private RedisCircuitBreaker sharedCircuitBreaker;
    private RouteSingleflight routeSingleflight;
    private List<Long> recordedBackoffWaits;
    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        sharedMeterRegistry = new SimpleMeterRegistry();
        sharedCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                sharedMeterRegistry
        );
        routeSingleflight = new RouteSingleflight(new SingleflightProperties(true), sharedMeterRegistry);
        recordedBackoffWaits = new ArrayList<>();
        lenient().when(routeBloomFilter.mightContain(anyString())).thenReturn(true);
        lenient().when(redisRouteCache.isEnabled()).thenReturn(true);
        lenient().when(redisRouteCache.currentInvalidationVersion(anyString())).thenReturn(OptionalLong.of(0L));
        lenient().when(redisRouteCache.putIfUnchanged(any(), anyLong()))
                .thenReturn(RedisRouteCache.PutResult.WRITTEN);
        lenient().when(routeDbBacksourceLimiter.execute(anyString(), any()))
                .thenAnswer(invocation -> {
                    @SuppressWarnings("unchecked")
                    Supplier<RouteSnapshot> loader = invocation.getArgument(1);
                    return loader.get();
                });
        redirectService = new RedirectServiceImpl(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );
    }

    @Test
    void servesActiveRedirectFromL1CacheWithZeroRedisAndZeroDatabaseCalls() {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloomFilter = mock(RouteBloomFilter.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter mockedDbBacksourceLimiter = mock(RouteDbBacksourceLimiter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                mockedBloomFilter,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot cached = new RouteSnapshot(
                10L,
                20L,
                "L1Hit001",
                "douyin",
                "https://example.com/l1-cached-target",
                "ACTIVE",
                "ACTIVE",
                FIXED_NOW.minusHours(1),
                FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.lookup("L1Hit001")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));

        RedirectTarget target = service.resolve("L1Hit001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "L1Hit001", "douyin", "https://example.com/l1-cached-target"
        ));
        verifyNoInteractions(
                mockedBloomFilter,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                redisRouteCache,
                mockedMapper
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void rejectsMissingShortCodeImmediatelyAtBloomFilterWithZeroDownstreamCalls() {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloomFilter = mock(RouteBloomFilter.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter mockedDbBacksourceLimiter = mock(RouteDbBacksourceLimiter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                mockedBloomFilter,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK
        );
        when(localRouteCache.lookup("MissBl01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(mockedBloomFilter.mightContain("MissBl01")).thenReturn(false);

        assertThatThrownBy(() -> service.resolve("MissBl01"))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("MissBl01");

        InOrder order = inOrder(localRouteCache, mockedBloomFilter);
        order.verify(localRouteCache).lookup("MissBl01");
        order.verify(mockedBloomFilter).mightContain("MissBl01");
        verifyNoInteractions(
                mockedRouteSingleflight,
                redisRouteCache,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                mockedMapper
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void validatesLinkStatusInMemoryOnL1HitWithoutTouchingRedisOrDatabase(String linkStatus, String expectedCode) {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloomFilter = mock(RouteBloomFilter.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter mockedDbBacksourceLimiter = mock(RouteDbBacksourceLimiter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                mockedBloomFilter,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Link01", "wechat", "https://example.com/blocked",
                linkStatus, "ACTIVE", null, null
        );
        when(localRouteCache.lookup("L1Link01")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));

        assertThatThrownBy(() -> service.resolve("L1Link01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(
                mockedBloomFilter,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                redisRouteCache,
                mockedMapper
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, CAMPAIGN_NOT_ACTIVE",
            "PAUSED, CAMPAIGN_PAUSED",
            "ENDED, CAMPAIGN_ENDED",
            "BANNED, CAMPAIGN_BANNED"
    })
    void validatesCampaignStatusInMemoryOnL1HitWithoutTouchingRedisOrDatabase(String campaignStatus, String expectedCode) {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloomFilter = mock(RouteBloomFilter.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter mockedDbBacksourceLimiter = mock(RouteDbBacksourceLimiter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                mockedBloomFilter,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Camp01", "wechat", "https://example.com/blocked",
                "ACTIVE", campaignStatus, null, null
        );
        when(localRouteCache.lookup("L1Camp01")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));

        assertThatThrownBy(() -> service.resolve("L1Camp01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(
                mockedBloomFilter,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                redisRouteCache,
                mockedMapper
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL1HitWithoutTouchingRedisOrDatabase() {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloomFilter = mock(RouteBloomFilter.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter mockedDbBacksourceLimiter = mock(RouteDbBacksourceLimiter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                mockedBloomFilter,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                sharedMeterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot notStarted = new RouteSnapshot(
                10L, 20L, "L1Fut001", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1)
        );
        when(localRouteCache.lookup("L1Fut001")).thenReturn(LocalRouteCache.LookupResult.freshHit(notStarted));

        assertThatThrownBy(() -> service.resolve("L1Fut001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_NOT_STARTED"));

        RouteSnapshot expired = new RouteSnapshot(
                10L, 21L, "L1Exp001", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1)
        );
        when(localRouteCache.lookup("L1Exp001")).thenReturn(LocalRouteCache.LookupResult.freshHit(expired));

        assertThatThrownBy(() -> service.resolve("L1Exp001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_EXPIRED"));

        verifyNoInteractions(
                mockedBloomFilter,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                mockedDbBacksourceLimiter,
                redisRouteCache,
                mockedMapper
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void servesActiveRedirectFromL2CacheWithZeroDatabaseReadsAndBackfillsL1Conditionally() {
        RouteSnapshot cached = new RouteSnapshot(
                10L,
                20L,
                "Hit00001",
                "douyin",
                "https://example.com/cached-target",
                "ACTIVE",
                "ACTIVE",
                FIXED_NOW.minusHours(1),
                FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.lookup("Hit00001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(7L);
        when(redisRouteCache.get("Hit00001")).thenReturn(Optional.of(cached));

        RedirectTarget target = redirectService.resolve("Hit00001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "Hit00001", "douyin", "https://example.com/cached-target"
        ));
        verifyNoInteractions(routeDistributedLock, routeDbBacksourceLimiter, routeSnapshotMapper);
        InOrder order = inOrder(localRouteCache, redisRouteCache);
        order.verify(localRouteCache).lookup("Hit00001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Hit00001");
        order.verify(localRouteCache).putIfUnchanged(cached, 7L);
        verify(redisRouteCache, never()).currentInvalidationVersion(anyString());
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void validatesLinkStatusInMemoryOnL2HitWithoutTouchingDatabaseAndBackfillsL1(String linkStatus, String expectedCode) {
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "HitLink1", "wechat", "https://example.com/blocked",
                linkStatus, "ACTIVE", null, null
        );
        when(localRouteCache.lookup("HitLink1")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(3L);
        when(redisRouteCache.get("HitLink1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitLink1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(routeDistributedLock, routeDbBacksourceLimiter, routeSnapshotMapper);
        verify(localRouteCache).putIfUnchanged(cached, 3L);
        verify(redisRouteCache, never()).currentInvalidationVersion(anyString());
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, CAMPAIGN_NOT_ACTIVE",
            "PAUSED, CAMPAIGN_PAUSED",
            "ENDED, CAMPAIGN_ENDED",
            "BANNED, CAMPAIGN_BANNED"
    })
    void validatesCampaignStatusInMemoryOnL2HitWithoutTouchingDatabaseAndBackfillsL1(String campaignStatus, String expectedCode) {
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "HitCamp1", "wechat", "https://example.com/blocked",
                "ACTIVE", campaignStatus, null, null
        );
        when(localRouteCache.lookup("HitCamp1")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(5L);
        when(redisRouteCache.get("HitCamp1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitCamp1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(routeDistributedLock, routeDbBacksourceLimiter, routeSnapshotMapper);
        verify(localRouteCache).putIfUnchanged(cached, 5L);
        verify(redisRouteCache, never()).currentInvalidationVersion(anyString());
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL2HitWithoutTouchingDatabase() {
        RouteSnapshot notStarted = new RouteSnapshot(
                10L, 20L, "HitFut01", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1)
        );
        when(localRouteCache.lookup("HitFut01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(2L);
        when(redisRouteCache.get("HitFut01")).thenReturn(Optional.of(notStarted));

        assertThatThrownBy(() -> redirectService.resolve("HitFut01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_NOT_STARTED"));

        RouteSnapshot expired = new RouteSnapshot(
                10L, 21L, "HitExp01", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1)
        );
        when(localRouteCache.lookup("HitExp01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("HitExp01")).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> redirectService.resolve("HitExp01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_EXPIRED"));

        verifyNoInteractions(routeDistributedLock, routeDbBacksourceLimiter, routeSnapshotMapper);
        verify(localRouteCache).putIfUnchanged(notStarted, 2L);
        verify(localRouteCache).putIfUnchanged(expired, 2L);
        verify(redisRouteCache, never()).currentInvalidationVersion(anyString());
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void queriesDatabaseAtomicallyOnceAndPopulatesBothL2AndL1CachesOnDoubleMiss() {
        when(localRouteCache.lookup("Miss0001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(11L);
        when(redisRouteCache.get("Miss0001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Miss0001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-miss-1"));
        RouteSnapshot expectedSnapshot = new RouteSnapshot(
                10L, 20L, "Miss0001", "wechat", "https://example.com/db-target",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
        );
        when(routeSnapshotMapper.selectByShortCode("Miss0001")).thenReturn(expectedSnapshot);

        RedirectTarget target = redirectService.resolve("Miss0001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "Miss0001", "wechat", "https://example.com/db-target"
        ));

        ArgumentCaptor<RouteSnapshot> l2Captor = ArgumentCaptor.forClass(RouteSnapshot.class);
        ArgumentCaptor<RouteSnapshot> l1Captor = ArgumentCaptor.forClass(RouteSnapshot.class);
        InOrder order = inOrder(localRouteCache, redisRouteCache, routeDistributedLock, routeSnapshotMapper);
        order.verify(localRouteCache).lookup("Miss0001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Miss0001");
        order.verify(routeDistributedLock).tryAcquire("Miss0001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Miss0001");
        order.verify(redisRouteCache).currentInvalidationVersion("Miss0001");
        order.verify(routeSnapshotMapper).selectByShortCode("Miss0001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).putIfUnchanged(l2Captor.capture(), eq(0L));
        order.verify(localRouteCache).putIfUnchanged(l1Captor.capture(), eq(11L));
        order.verify(routeDistributedLock).release("Miss0001", "tok-miss-1");
        verify(routeSnapshotMapper, times(1)).selectByShortCode("Miss0001");
        assertThat(l2Captor.getValue()).isEqualTo(expectedSnapshot);
        assertThat(l1Captor.getValue()).isEqualTo(expectedSnapshot);
        assertThat(recordedBackoffWaits).isEmpty();
    }

    @Test
    void populatesBothL2AndL1CachesOnMissBeforeRunningSharedValidationForInactiveLink() {
        when(localRouteCache.lookup("MissPau1")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(9L);
        when(redisRouteCache.get("MissPau1")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("MissPau1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-pau-1"));
        RouteSnapshot expected = new RouteSnapshot(
                11L, 21L, "MissPau1", "douyin", "https://example.com/paused",
                "PAUSED", "ACTIVE", null, null
        );
        when(routeSnapshotMapper.selectByShortCode("MissPau1")).thenReturn(expected);

        assertThatThrownBy(() -> redirectService.resolve("MissPau1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("TRACKING_LINK_PAUSED"));

        verify(routeSnapshotMapper, times(1)).selectByShortCode("MissPau1");
        verify(redisRouteCache).putIfUnchanged(expected, 0L);
        verify(localRouteCache).putIfUnchanged(expected, 9L);
        verify(routeDistributedLock).release("MissPau1", "tok-pau-1");
    }

    @Test
    void doesNotPopulateL1OrL2CacheAndStillReleasesLockWhenRouteSnapshotIsMissingOrMismatched() {
        when(localRouteCache.lookup("NoSuch01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("NoSuch01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("NoSuch01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-1"));
        when(routeSnapshotMapper.selectByShortCode("NoSuch01")).thenReturn(null);

        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verify(routeSnapshotMapper, times(1)).selectByShortCode("NoSuch01");
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("NoSuch01", "tok-404-1");

        when(localRouteCache.lookup("AbCd1234")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("AbCd1234")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("AbCd1234"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-2"));
        when(routeSnapshotMapper.selectByShortCode("AbCd1234"))
                .thenReturn(new RouteSnapshot(
                        12L, 22L, "abcd1234", "wechat", "https://example.com/lower", "ACTIVE", "ACTIVE", null, null
                ));

        assertThatThrownBy(() -> redirectService.resolve("AbCd1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verify(routeSnapshotMapper, times(1)).selectByShortCode("AbCd1234");
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("AbCd1234", "tok-404-2");

        when(localRouteCache.lookup("Trim0001 ")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("Trim0001 ")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Trim0001 "))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-3"));
        when(routeSnapshotMapper.selectByShortCode("Trim0001 "))
                .thenReturn(new RouteSnapshot(
                        13L, 23L, "Trim0001", "wechat", "https://example.com/trimmed", "ACTIVE", "ACTIVE", null, null
                ));

        assertThatThrownBy(() -> redirectService.resolve("Trim0001 "))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verify(routeSnapshotMapper, times(1)).selectByShortCode("Trim0001 ");
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("Trim0001 ", "tok-404-3");
    }

    @Test
    void servesFromL2DoubleCheckInsideDistributedLockWithZeroDatabaseReadsAndReleasesLock() {
        RouteSnapshot populatedByPeer = new RouteSnapshot(
                10L, 20L, "LockDc01", "douyin", "https://example.com/peer-populated",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.lookup("LockDc01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(4L, 5L);
        when(redisRouteCache.get("LockDc01"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(populatedByPeer));
        when(routeDistributedLock.tryAcquire("LockDc01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-dc-1"));

        RedirectTarget target = redirectService.resolve("LockDc01");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "LockDc01", "douyin", "https://example.com/peer-populated"
        ));
        verifyNoInteractions(routeDbBacksourceLimiter, routeSnapshotMapper);
        verify(redisRouteCache, never()).put(any());
        verify(routeDistributedLock, never()).recordFallback();
        InOrder order = inOrder(redisRouteCache, routeDistributedLock, localRouteCache);
        order.verify(redisRouteCache).get("LockDc01");
        order.verify(routeDistributedLock).tryAcquire("LockDc01");
        order.verify(redisRouteCache).get("LockDc01");
        order.verify(localRouteCache).putIfUnchanged(populatedByPeer, 5L);
        order.verify(routeDistributedLock).release("LockDc01", "tok-dc-1");
        assertThat(recordedBackoffWaits).isEmpty();
    }

    @Test
    void backsOffOnContentionAndServesFromL2DoubleCheckWithZeroDatabaseReads() {
        RouteSnapshot populatedByPeer = new RouteSnapshot(
                10L, 20L, "ContHt01", "wechat", "https://example.com/contended-l2-hit",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.lookup("ContHt01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(1L, 2L, 3L);
        when(redisRouteCache.get("ContHt01"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(populatedByPeer));
        when(routeDistributedLock.tryAcquire("ContHt01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);

        RedirectTarget target = redirectService.resolve("ContHt01");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "ContHt01", "wechat", "https://example.com/contended-l2-hit"
        ));
        assertThat(recordedBackoffWaits).containsExactly(30L, 30L);
        verifyNoInteractions(routeDbBacksourceLimiter, routeSnapshotMapper);
        verify(localRouteCache).putIfUnchanged(populatedByPeer, 3L);
        verify(redisRouteCache, never()).put(any());
        verify(routeDistributedLock, times(2)).tryAcquire("ContHt01");
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void acquiresLockOnRetryAfterContentionAndLoadsFromDatabaseWithRelease() {
        when(localRouteCache.lookup("ContAcq1")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(10L, 11L, 12L);
        when(redisRouteCache.get("ContAcq1")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContAcq1"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-retry-1"));
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(routeSnapshotMapper.selectByShortCode("ContAcq1"))
                .thenReturn(new RouteSnapshot(
                        15L, 25L, "ContAcq1", "douyin", "https://example.com/retry-db",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                ));

        RedirectTarget target = redirectService.resolve("ContAcq1");

        assertThat(target).isEqualTo(new RedirectTarget(
                15L, 25L, "ContAcq1", "douyin", "https://example.com/retry-db"
        ));
        assertThat(recordedBackoffWaits).containsExactly(30L);
        verify(routeSnapshotMapper, times(1)).selectByShortCode("ContAcq1");
        verify(redisRouteCache, times(3)).get("ContAcq1");
        verify(redisRouteCache, times(1)).putIfUnchanged(any(), eq(0L));
        verify(localRouteCache).putIfUnchanged(any(), eq(12L));
        verify(routeDistributedLock).release("ContAcq1", "tok-retry-1");
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void fallsBackToDatabaseAndRecordsMetricWhenContentionRetriesExhausted() {
        when(localRouteCache.lookup("ContFb01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(20L);
        when(redisRouteCache.get("ContFb01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContFb01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(3);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(routeSnapshotMapper.selectByShortCode("ContFb01"))
                .thenReturn(new RouteSnapshot(
                        16L, 26L, "ContFb01", "wechat", "https://example.com/fallback-db",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                ));

        RedirectTarget target = redirectService.resolve("ContFb01");

        assertThat(target).isEqualTo(new RedirectTarget(
                16L, 26L, "ContFb01", "wechat", "https://example.com/fallback-db"
        ));
        assertThat(recordedBackoffWaits).containsExactly(30L, 30L, 30L);
        verify(routeDistributedLock, times(4)).tryAcquire("ContFb01");
        verify(routeDistributedLock, times(1)).recordFallback();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeSnapshotMapper, times(1)).selectByShortCode("ContFb01");
        verify(redisRouteCache, times(1)).putIfUnchanged(any(), eq(0L));
        verify(localRouteCache, times(1)).putIfUnchanged(any(), eq(20L));
    }

    @Test
    void restoresInterruptFlagAndFallsBackToDatabaseImmediatelyWhenBackoffWaitIsInterrupted() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RedirectService interruptingService = new RedirectServiceImpl(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                realLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK,
                waitMs -> {
                    recordedBackoffWaits.add(waitMs);
                    throw new InterruptedException("simulated thread interrupt during backoff");
                }
        );

        RouteSnapshot expectedSnapshot = new RouteSnapshot(
                17L, 27L, "ContIn01", "weibo", "https://example.com/interrupted-db",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
        );
        AtomicBoolean interruptedDuringDbQuery = new AtomicBoolean(false);
        when(localRouteCache.lookup("ContIn01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(30L);
        when(redisRouteCache.get("ContIn01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContIn01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(routeSnapshotMapper.selectByShortCode("ContIn01")).thenAnswer(invocation -> {
            interruptedDuringDbQuery.set(Thread.currentThread().isInterrupted());
            assertThat(realLimiter.inFlight()).isEqualTo(1);
            assertThat(realLimiter.availablePermits()).isZero();
            return expectedSnapshot;
        });

        try {
            RedirectTarget target = interruptingService.resolve("ContIn01");

            assertThat(target).isEqualTo(new RedirectTarget(
                    17L, 27L, "ContIn01", "weibo", "https://example.com/interrupted-db"
            ));
            assertThat(interruptedDuringDbQuery).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(recordedBackoffWaits).containsExactly(30L);
            verify(routeDistributedLock, times(1)).tryAcquire("ContIn01");
            verify(routeDistributedLock, never()).release(any(), any());
            verify(routeDistributedLock, never()).recordFallback();
            verify(routeSnapshotMapper, times(1)).selectByShortCode("ContIn01");
            verify(redisRouteCache, times(1)).putIfUnchanged(expectedSnapshot, 0L);
            verify(localRouteCache, times(1)).putIfUnchanged(expectedSnapshot, 30L);
            assertThat(realLimiter.inFlight()).isZero();
            assertThat(realLimiter.availablePermits()).isEqualTo(1);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "acquired").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "interrupted").counter().count()).isZero();
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "rejected").counter().count()).isZero();
        } finally {
            // 清理测试线程中断标记，避免污染同一线程执行的后续测试用例
            Thread.interrupted();
        }
    }

    @Test
    void failsFastWithOverloadedExceptionWhenBackoffIsInterruptedAndDbPermitsAreSaturated() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofSeconds(5), 2),
                meterRegistry
        );
        RedirectService interruptingService = new RedirectServiceImpl(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                realLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK,
                waitMs -> {
                    recordedBackoffWaits.add(waitMs);
                    throw new InterruptedException("simulated thread interrupt during backoff");
                }
        );

        when(localRouteCache.lookup("ContIn02")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(31L);
        when(redisRouteCache.get("ContIn02")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContIn02"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);

        CountDownLatch permitHeld = new CountDownLatch(1);
        CountDownLatch releasePermit = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> permitHolder = executor.submit(() -> realLimiter.execute("HoldIn01", () -> {
                permitHeld.countDown();
                try {
                    assertThat(releasePermit.await(5, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Interrupted while holding DB backsource permit", interruptedException);
                }
                return "held";
            }));

            assertThat(permitHeld.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(realLimiter.inFlight()).isEqualTo(1);
            assertThat(realLimiter.availablePermits()).isZero();

            try {
                assertThatThrownBy(() -> interruptingService.resolve("ContIn02"))
                        .isInstanceOf(RouteBacksourceOverloadedException.class)
                        .satisfies(ex -> {
                            RouteBacksourceOverloadedException overloaded = (RouteBacksourceOverloadedException) ex;
                            assertThat(overloaded.getShortCode()).isEqualTo("ContIn02");
                            assertThat(overloaded.getRetryAfterSeconds()).isEqualTo(2);
                        });

                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                // 清理测试线程中断标记，避免影响后续等待持证线程释放与同线程其他用例
                Thread.interrupted();
            }

            assertThat(recordedBackoffWaits).containsExactly(30L);
            verify(routeDistributedLock, times(1)).tryAcquire("ContIn02");
            verify(routeDistributedLock, never()).release(any(), any());
            verify(routeDistributedLock, never()).recordFallback();
            verifyNoInteractions(routeSnapshotMapper);
            verify(redisRouteCache, never()).put(any());
            verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "acquired").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "interrupted").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "rejected").counter().count()).isZero();
            // 绝不能因当前线程被中断而误释放另一线程持有的 DB 回源许可
            assertThat(realLimiter.inFlight()).isEqualTo(1);
            assertThat(realLimiter.availablePermits()).isZero();

            releasePermit.countDown();
            assertThat(permitHolder.get(5, TimeUnit.SECONDS)).isEqualTo("held");
            assertThat(realLimiter.inFlight()).isZero();
            assertThat(realLimiter.availablePermits()).isEqualTo(1);
        } finally {
            Thread.interrupted();
            releasePermit.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void fallsBackImmediatelyWithZeroBackoffWhenLockReturnsErrorOrBypassed() {
        when(localRouteCache.lookup("LockEr01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(40L);
        when(redisRouteCache.get("LockEr01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("LockEr01"))
                .thenReturn(RouteDistributedLock.LockAttempt.error());
        when(routeSnapshotMapper.selectByShortCode("LockEr01"))
                .thenReturn(new RouteSnapshot(
                        18L, 28L, "LockEr01", "wechat", "https://example.com/error-db",
                        "ACTIVE", "ACTIVE", null, null
                ));

        RedirectTarget errorTarget = redirectService.resolve("LockEr01");
        assertThat(errorTarget.targetUrl()).isEqualTo("https://example.com/error-db");

        when(localRouteCache.lookup("LockBp01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(redisRouteCache.get("LockBp01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("LockBp01"))
                .thenReturn(RouteDistributedLock.LockAttempt.bypassed());
        when(routeSnapshotMapper.selectByShortCode("LockBp01"))
                .thenReturn(new RouteSnapshot(
                        19L, 29L, "LockBp01", "douyin", "https://example.com/bypass-db",
                        "ACTIVE", "ACTIVE", null, null
                ));

        RedirectTarget bypassTarget = redirectService.resolve("LockBp01");
        assertThat(bypassTarget.targetUrl()).isEqualTo("https://example.com/bypass-db");

        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeSnapshotMapper, times(1)).selectByShortCode("LockEr01");
        verify(routeSnapshotMapper, times(1)).selectByShortCode("LockBp01");
        verify(routeDistributedLock, never()).retryMaxAttempts();
        verify(routeDistributedLock, never()).retryWaitMs();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void exitsContentionRetryLoopImmediatelyWhenSubsequentAcquireReturnsError() {
        when(localRouteCache.lookup("ContEr01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(50L);
        when(redisRouteCache.get("ContEr01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContEr01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.error());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(routeSnapshotMapper.selectByShortCode("ContEr01"))
                .thenReturn(new RouteSnapshot(
                        22L, 32L, "ContEr01", "wechat", "https://example.com/retry-error-db",
                        "ACTIVE", "ACTIVE", null, null
                ));

        RedirectTarget target = redirectService.resolve("ContEr01");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/retry-error-db");
        // 第 1 次重试即遇到 Redis ERROR，必须立刻降级回源，不得空等剩余 4 轮退避
        assertThat(recordedBackoffWaits).containsExactly(30L);
        verify(routeDistributedLock, times(2)).tryAcquire("ContEr01");
        verify(routeDistributedLock, never()).recordFallback();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeSnapshotMapper, times(1)).selectByShortCode("ContEr01");
    }

    @Test
    void bypassesDistributedLockCompletelyWhenL2CacheIsDisabled() {
        when(localRouteCache.lookup("L2Off001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(61L);
        when(redisRouteCache.get("L2Off001")).thenReturn(Optional.empty());
        when(redisRouteCache.isEnabled()).thenReturn(false);
        RouteSnapshot expectedSnapshot = new RouteSnapshot(
                23L, 33L, "L2Off001", "wechat", "https://example.com/l2-off-db",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
        );
        when(routeSnapshotMapper.selectByShortCode("L2Off001")).thenReturn(expectedSnapshot);

        RedirectTarget target = redirectService.resolve("L2Off001");

        assertThat(target).isEqualTo(new RedirectTarget(
                23L, 33L, "L2Off001", "wechat", "https://example.com/l2-off-db"
        ));
        verifyNoInteractions(routeDistributedLock);
        assertThat(recordedBackoffWaits).isEmpty();

        InOrder order = inOrder(localRouteCache, redisRouteCache, routeSnapshotMapper);
        order.verify(localRouteCache).lookup("L2Off001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("L2Off001");
        order.verify(redisRouteCache).isEnabled();
        order.verify(routeSnapshotMapper).selectByShortCode("L2Off001");
        order.verify(redisRouteCache).put(expectedSnapshot);
        order.verify(localRouteCache).putIfUnchanged(expectedSnapshot, 61L);
        verify(routeSnapshotMapper, times(1)).selectByShortCode("L2Off001");
    }

    @Test
    void skipsRedisLockAndBackoffWithRealDisabledL2CacheEvenWhenLockIsEnabled() {
        StringRedisTemplate untouchedTemplate = mock(StringRedisTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry
        );
        RedisRouteCache disabledRedisCache = new RedisRouteCache(
                untouchedTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(false, "cl:route:", 300, 60),
                realCircuitBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDistributedLock enabledDistributedLock = new RouteDistributedLock(
                untouchedTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                realCircuitBreaker,
                meterRegistry
        );
        RouteBloomFilter disabledBloomFilter = new RouteBloomFilter(
                untouchedTemplate,
                new BloomFilterProperties(false, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                realCircuitBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realDbBacksourceLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RedirectService serviceWithRealCaches = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                disabledBloomFilter,
                disabledRedisCache,
                realSingleflight,
                enabledDistributedLock,
                realDbBacksourceLimiter,
                realCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );

        when(routeSnapshotMapper.selectByShortCode("L2Off002"))
                .thenReturn(new RouteSnapshot(
                        24L, 34L, "L2Off002", "douyin", "https://example.com/l2-off-real",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                ));

        RedirectTarget first = serviceWithRealCaches.resolve("L2Off002");
        RedirectTarget second = serviceWithRealCaches.resolve("L2Off002");

        assertThat(first).isEqualTo(new RedirectTarget(
                24L, 34L, "L2Off002", "douyin", "https://example.com/l2-off-real"
        ));
        assertThat(second).isEqualTo(first);
        verifyNoInteractions(untouchedTemplate);
        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeSnapshotMapper, times(1)).selectByShortCode("L2Off002");
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "miss").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, "bypass").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "acquired").counter().count()).isZero();
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "contended").counter().count()).isZero();
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "bypass").counter().count()).isZero();
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "error").counter().count()).isZero();
        assertThat(meterRegistry.get(RouteDistributedLock.FALLBACK_METRIC).counter().count()).isZero();
    }

    @Test
    void preventsStaleL1BackfillWhenSingleEvictOccursDuringConcurrentL2Read() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RedirectService service = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleActiveSnapshot = new RouteSnapshot(
                10L, 20L, "Race0001", "douyin", "https://example.com/stale-active",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        CountDownLatch l2ReadEntered = new CountDownLatch(1);
        CountDownLatch allowL2ReadToReturn = new CountDownLatch(1);
        AtomicBoolean firstL2Read = new AtomicBoolean(true);

        when(redisRouteCache.get("Race0001")).thenAnswer(invocation -> {
            if (firstL2Read.compareAndSet(true, false)) {
                l2ReadEntered.countDown();
                assertThat(allowL2ReadToReturn.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.of(staleActiveSnapshot);
            }
            // 写失效已删除 L2，后续请求将 L2 MISS 回源数据库
            return Optional.empty();
        });
        when(routeDistributedLock.tryAcquire("Race0001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-race-1"));
        when(routeSnapshotMapper.selectByShortCode("Race0001"))
                .thenReturn(new RouteSnapshot(
                        10L, 20L, "Race0001", "douyin", "https://example.com/stale-active",
                        "DISABLED", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
                ));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RedirectTarget> inFlightRead = executor.submit(() -> service.resolve("Race0001"));

            // 1. 确认读线程已经完成 L1 MISS、采样代次并进入 L2 读取
            assertThat(l2ReadEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // 2. 写事务提交后主线程执行 L1 单删失效，推进代次
            realLocalCache.evict("Race0001");
            // 3. 放行慢读线程拿回旧快照并尝试回填 L1
            allowL2ReadToReturn.countDown();

            RedirectTarget inFlightTarget = inFlightRead.get(5, TimeUnit.SECONDS);
            assertThat(inFlightTarget.shortCode()).isEqualTo("Race0001");

            // 4. L1 中绝不能存在被复活的旧 ACTIVE 快照，且记录了跳过回填指标
            assertThat(realLocalCache.lookup("Race0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 5. 后续读请求必须 L1 MISS 回源读到最新的 DISABLED 状态，返回 410
            assertThatThrownBy(() -> service.resolve("Race0001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("TRACKING_LINK_DISABLED"));
            verify(routeSnapshotMapper, times(1)).selectByShortCode("Race0001");
            verify(routeDistributedLock).release("Race0001", "tok-race-1");
        } finally {
            allowL2ReadToReturn.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void preventsStaleL1BackfillWhenBatchEvictAllOccursDuringConcurrentDatabaseRead() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RedirectService service = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        CountDownLatch dbReadEntered = new CountDownLatch(1);
        CountDownLatch allowDbReadToReturn = new CountDownLatch(1);
        AtomicBoolean firstDbRead = new AtomicBoolean(true);

        when(redisRouteCache.get("BatchR01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("BatchR01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-batch-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-batch-2"));
        when(routeSnapshotMapper.selectByShortCode("BatchR01")).thenAnswer(invocation -> {
            if (firstDbRead.compareAndSet(true, false)) {
                dbReadEntered.countDown();
                assertThat(allowDbReadToReturn.await(5, TimeUnit.SECONDS)).isTrue();
                return new RouteSnapshot(
                        50L, 31L, "BatchR01", "wechat", "https://example.com/campaign-active",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                );
            }
            return new RouteSnapshot(
                    50L, 31L, "BatchR01", "wechat", "https://example.com/campaign-active",
                    "ACTIVE", "PAUSED", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
            );
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RedirectTarget> inFlightRead = executor.submit(() -> service.resolve("BatchR01"));

            // 1. 确认读线程已经进入数据库回源读取旧活动状态
            assertThat(dbReadEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // 2. 活动更新事务提交后主线程执行批量 evictAll，推进代次
            realLocalCache.evictAll(List.of("BatchR01", "BatchR02"));
            // 3. 放行慢读线程完成回源并尝试回填 L1
            allowDbReadToReturn.countDown();

            RedirectTarget inFlightTarget = inFlightRead.get(5, TimeUnit.SECONDS);
            assertThat(inFlightTarget.shortCode()).isEqualTo("BatchR01");

            // 4. L1 中绝不能存在被复活的旧 ACTIVE 快照
            assertThat(realLocalCache.lookup("BatchR01").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 5. 后续读请求必须 L1 MISS 并回源看到最新 PAUSED 活动状态
            assertThatThrownBy(() -> service.resolve("BatchR01"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("CAMPAIGN_PAUSED"));
            verify(routeSnapshotMapper, times(2)).selectByShortCode("BatchR01");
            verify(routeDistributedLock).release("BatchR01", "tok-batch-1");
            verify(routeDistributedLock).release("BatchR01", "tok-batch-2");
        } finally {
            allowDbReadToReturn.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToDatabaseWhenRedisOutageOccursAndServesSubsequentReadFromL1() {
        StringRedisTemplate failingTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> failingOps = mock(ValueOperations.class);
        when(failingTemplate.opsForValue()).thenReturn(failingOps);
        when(failingOps.get("cl:route:Degr0001"))
                .thenThrow(new RedisConnectionFailureException("Redis read timeout"));
        when(failingOps.setIfAbsent(eq("cl:lock:route:Degr0001"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenThrow(new RedisConnectionFailureException("Redis lock timeout"));
        when(failingTemplate.execute(any(), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Redis bloom timeout"));
        when(failingTemplate.execute(
                any(RedisScript.class),
                eq(List.of("cl:route:Degr0001", "cl:route:inv:Degr0001")),
                anyString(),
                anyString(),
                anyString()
        )).thenThrow(new RedisConnectionFailureException("Redis write timeout"));

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteBloomFilter realBloomFilter = new RouteBloomFilter(
                failingTemplate,
                new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                realCircuitBreaker,
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                failingTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                realCircuitBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                failingTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                realCircuitBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realDbBacksourceLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RedirectService serviceWithRealCaches = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                realBloomFilter,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                realDbBacksourceLimiter,
                realCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );

        when(routeSnapshotMapper.selectByShortCode("Degr0001"))
                .thenReturn(new RouteSnapshot(
                        40L, 30L, "Degr0001", "weibo", "https://example.com/degraded",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                ));

        RedirectTarget first = serviceWithRealCaches.resolve("Degr0001");
        RedirectTarget second = serviceWithRealCaches.resolve("Degr0001");

        assertThat(first.targetUrl()).isEqualTo("https://example.com/degraded");
        assertThat(second).isEqualTo(first);
        // 首次 L1 miss -> L2 error -> 分布式锁 error 立即降级（0 退避等待）-> DB 回源并回填 L1；第二次直接命中 L1
        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeSnapshotMapper, times(1)).selectByShortCode("Degr0001");
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "miss").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "error").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, "error").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.WRITE_FAILED_METRIC).counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "error").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDistributedLock.FALLBACK_METRIC).counter().count()).isZero();
    }

    @Test
    void coalesces32ConcurrentL1AndL2MissesIntoSingleDatabaseLoadAndSingleL2Write() throws Exception {
        int concurrency = 32;
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch dbLoadEntered = new CountDownLatch(1);
        CountDownLatch releaseDbLoad = new CountDownLatch(1);

        RouteSnapshot expectedSnapshot = new RouteSnapshot(
                10L, 20L, "Hot00001", "douyin", "https://example.com/hot-campaign",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RedirectTarget expectedTarget = new RedirectTarget(
                10L, 20L, "Hot00001", "douyin", "https://example.com/hot-campaign"
        );

        when(redisRouteCache.get("Hot00001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Hot00001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-hot-1"));
        when(mockedMapper.selectByShortCode("Hot00001")).thenAnswer(invocation -> {
            dbLoadEntered.countDown();
            assertThat(releaseDbLoad.await(5, TimeUnit.SECONDS)).isTrue();
            return expectedSnapshot;
        });

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<RedirectTarget>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    allReady.countDown();
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.resolve("Hot00001");
                }));
            }

            assertThat(allReady.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();

            assertThat(dbLoadEntered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced")
                    .counter()
                    .count() == concurrency - 1);

            releaseDbLoad.countDown();

            for (Future<RedirectTarget> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isEqualTo(expectedTarget);
            }

            verify(mockedMapper, times(1)).selectByShortCode("Hot00001");
            verify(redisRouteCache, times(1)).putIfUnchanged(expectedSnapshot, 0L);
            verify(routeDistributedLock, times(1)).tryAcquire("Hot00001");
            verify(routeDistributedLock, times(1)).release("Hot00001", "tok-hot-1");
            assertThat(meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "leader").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter().count()).isEqualTo(31.0);
            assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();

            // 后续请求直接命中 L1，不再进入 Singleflight、分布式锁、Redis 或数据库
            assertThat(service.resolve("Hot00001")).isEqualTo(expectedTarget);
            verify(mockedMapper, times(1)).selectByShortCode("Hot00001");
            verify(redisRouteCache, times(1)).putIfUnchanged(expectedSnapshot, 0L);
            verify(routeDistributedLock, times(1)).tryAcquire("Hot00001");
            assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                    .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        } finally {
            startGate.countDown();
            releaseDbLoad.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void propagates404ExceptionToAllConcurrentMissCallersWithoutCachingFailure() throws Exception {
        int concurrency = 16;
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch dbLoadEntered = new CountDownLatch(1);
        CountDownLatch releaseDbLoad = new CountDownLatch(1);

        when(redisRouteCache.get("Miss4041")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Miss4041"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-sf"));
        when(mockedMapper.selectByShortCode("Miss4041")).thenAnswer(invocation -> {
            dbLoadEntered.countDown();
            assertThat(releaseDbLoad.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        });

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<RedirectTarget>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    allReady.countDown();
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.resolve("Miss4041");
                }));
            }

            assertThat(allReady.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();

            assertThat(dbLoadEntered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced")
                    .counter()
                    .count() == concurrency - 1);

            releaseDbLoad.countDown();

            for (Future<RedirectTarget> future : futures) {
                assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(TrackingLinkNotFoundException.class)
                        .cause()
                        .hasMessageContaining("Miss4041");
            }

            verify(mockedMapper, times(1)).selectByShortCode("Miss4041");
            verify(redisRouteCache, never()).put(any());
            verify(routeDistributedLock, times(1)).tryAcquire("Miss4041");
            verify(routeDistributedLock, times(1)).release("Miss4041", "tok-404-sf");
            assertThat(realLocalCache.lookup("Miss4041").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
        } finally {
            startGate.countDown();
            releaseDbLoad.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void fallsBackImmediatelyWithZeroBackoffWhenLockReturnsCircuitOpen() {
        when(localRouteCache.lookup("CbLock01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(70L);
        when(redisRouteCache.get("CbLock01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("CbLock01"))
                .thenReturn(RouteDistributedLock.LockAttempt.circuitOpen());
        when(routeSnapshotMapper.selectByShortCode("CbLock01"))
                .thenReturn(new RouteSnapshot(
                        25L, 35L, "CbLock01", "wechat", "https://example.com/cb-lock-open",
                        "ACTIVE", "ACTIVE", null, null
                ));

        RedirectTarget target = redirectService.resolve("CbLock01");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/cb-lock-open");
        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeSnapshotMapper, times(1)).selectByShortCode("CbLock01");
        verify(routeDistributedLock, never()).retryMaxAttempts();
        verify(routeDistributedLock, never()).retryWaitMs();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void exitsContentionRetryLoopImmediatelyWhenSubsequentAcquireReturnsCircuitOpen() {
        when(localRouteCache.lookup("CbRetr01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(71L);
        when(redisRouteCache.get("CbRetr01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("CbRetr01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.circuitOpen());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(routeSnapshotMapper.selectByShortCode("CbRetr01"))
                .thenReturn(new RouteSnapshot(
                        26L, 36L, "CbRetr01", "douyin", "https://example.com/cb-retry-open",
                        "ACTIVE", "ACTIVE", null, null
                ));

        RedirectTarget target = redirectService.resolve("CbRetr01");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/cb-retry-open");
        assertThat(recordedBackoffWaits).containsExactly(30L);
        verify(routeDistributedLock, times(2)).tryAcquire("CbRetr01");
        verify(routeDistributedLock, never()).recordFallback();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeSnapshotMapper, times(1)).selectByShortCode("CbRetr01");
    }

    @Test
    void servesRedirectCleanlyViaDatabaseWithZeroRedisCallsWhenSharedCircuitBreakerIsOpen() {
        StringRedisTemplate untouchedTemplate = mock(StringRedisTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 2),
                meterRegistry,
                () -> 1_000_000_000L
        );
        openBreaker.onFailure(openBreaker.tryAcquirePermission());
        assertThat(openBreaker.isOpen()).isTrue();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteBloomFilter realBloomFilter = new RouteBloomFilter(
                untouchedTemplate,
                new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                openBreaker,
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                untouchedTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                openBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                untouchedTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                openBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realDbBacksourceLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RedirectService serviceWithOpenBreaker = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                realBloomFilter,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                realDbBacksourceLimiter,
                openBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );

        when(routeSnapshotMapper.selectByShortCode("CbOpen01"))
                .thenReturn(new RouteSnapshot(
                        60L, 70L, "CbOpen01", "douyin", "https://example.com/circuit-open-ok",
                        "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
                ));

        RedirectTarget first = serviceWithOpenBreaker.resolve("CbOpen01");
        RedirectTarget second = serviceWithOpenBreaker.resolve("CbOpen01");

        assertThat(first).isEqualTo(new RedirectTarget(
                60L, 70L, "CbOpen01", "douyin", "https://example.com/circuit-open-ok"
        ));
        assertThat(second).isEqualTo(first);
        // 熔断器打开期间全链路 0 次触碰 Redis、0 次退避等待，并成功回填 L1 供后续请求直接命中
        verifyNoInteractions(untouchedTemplate);
        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeSnapshotMapper, times(1)).selectByShortCode("CbOpen01");
        assertThat(meterRegistry.get(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "circuit_open").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, "circuit_open").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "circuit_open").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisCircuitBreaker.CALLS_METRIC)
                .tag(RedisCircuitBreaker.OUTCOME_TAG, "short_circuited").counter().count()).isEqualTo(4.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                .tag(RouteDbBacksourceLimiter.RESULT_TAG, "acquired").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();
    }

    @Test
    void releasesDbBacksourcePermitImmediatelyAfterDatabaseQueryBeforeRedisWriteAndLockRelease() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );
        RedirectService service = new RedirectServiceImpl(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                realLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot expected = new RouteSnapshot(
                70L, 80L, "Scope001", "douyin", "https://example.com/permit-scope",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.lookup("Scope001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(99L);
        when(redisRouteCache.get("Scope001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Scope001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-scope-1"));

        AtomicBoolean permitHeldDuringDbQuery = new AtomicBoolean(false);
        AtomicBoolean permitReleasedBeforeL2Put = new AtomicBoolean(false);
        AtomicBoolean permitReleasedBeforeL1Put = new AtomicBoolean(false);
        AtomicBoolean permitReleasedBeforeLockRelease = new AtomicBoolean(false);

        when(routeSnapshotMapper.selectByShortCode("Scope001")).thenAnswer(invocation -> {
            permitHeldDuringDbQuery.set(realLimiter.inFlight() == 1 && realLimiter.availablePermits() == 0);
            return expected;
        });
        doAnswer(invocation -> {
            permitReleasedBeforeL2Put.set(realLimiter.inFlight() == 0 && realLimiter.availablePermits() == 1);
            return RedisRouteCache.PutResult.WRITTEN;
        }).when(redisRouteCache).putIfUnchanged(expected, 0L);
        doAnswer(invocation -> {
            permitReleasedBeforeL1Put.set(realLimiter.inFlight() == 0 && realLimiter.availablePermits() == 1);
            return null;
        }).when(localRouteCache).putIfUnchanged(expected, 99L);
        doAnswer(invocation -> {
            permitReleasedBeforeLockRelease.set(realLimiter.inFlight() == 0 && realLimiter.availablePermits() == 1);
            return null;
        }).when(routeDistributedLock).release("Scope001", "tok-scope-1");

        RedirectTarget target = service.resolve("Scope001");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/permit-scope");
        assertThat(permitHeldDuringDbQuery).isTrue();
        assertThat(permitReleasedBeforeL2Put).isTrue();
        assertThat(permitReleasedBeforeL1Put).isTrue();
        assertThat(permitReleasedBeforeLockRelease).isTrue();
        assertThat(realLimiter.inFlight()).isZero();
        assertThat(realLimiter.availablePermits()).isEqualTo(1);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                .tag(RouteDbBacksourceLimiter.RESULT_TAG, "acquired").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectsBacksourceOverloadWithoutWritingCachesOrTrippingRedisCircuitBreakerAndReleasesLock() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get("cl:route:Over0001")).thenReturn(null);
        when(valueOps.setIfAbsent(eq("cl:lock:route:Over0001"), anyString(), eq(Duration.ofMillis(3000))))
                .thenReturn(true);
        when(redisTemplate.execute(any(), eq(List.of("cl:lock:route:Over0001")), anyString()))
                .thenReturn(1L);

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 2),
                meterRegistry
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteBloomFilter disabledBloomFilter = new RouteBloomFilter(
                redisTemplate,
                new BloomFilterProperties(false, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                realCircuitBreaker,
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                redisTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                realCircuitBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                redisTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                realCircuitBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 2),
                meterRegistry
        );
        RedirectService service = new RedirectServiceImpl(
                routeSnapshotMapper,
                realLocalCache,
                disabledBloomFilter,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                realLimiter,
                realCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        try (RouteDbBacksourceLimiter.Permit ignored = realLimiter.tryAcquire("Held0001").orElseThrow()) {
            assertThatThrownBy(() -> service.resolve("Over0001"))
                    .isInstanceOf(RouteBacksourceOverloadedException.class)
                    .satisfies(ex -> {
                        RouteBacksourceOverloadedException overloaded = (RouteBacksourceOverloadedException) ex;
                        assertThat(overloaded.getShortCode()).isEqualTo("Over0001");
                        assertThat(overloaded.getRetryAfterSeconds()).isEqualTo(2);
                    });
        }

        verifyNoInteractions(routeSnapshotMapper);
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
        assertThat(realLocalCache.lookup("Over0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(realCircuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(meterRegistry.get(RedisCircuitBreaker.TRANSITIONS_METRIC)
                .tag(RedisCircuitBreaker.FROM_TAG, "closed")
                .tag(RedisCircuitBreaker.TO_TAG, "open").counter().count()).isZero();
        assertThat(meterRegistry.get(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "released").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                .tag(RouteDbBacksourceLimiter.RESULT_TAG, "rejected").counter().count()).isEqualTo(1.0);
        assertThat(realLimiter.inFlight()).isZero();
        assertThat(realLimiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void cleansUpSingleflightFutureOnBacksourceOverloadSoSubsequentRequestSucceedsOncePermitsFree() throws Exception {
        int concurrency = 8;
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                realLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch l2CheckEntered = new CountDownLatch(1);
        CountDownLatch releaseL2Check = new CountDownLatch(1);
        AtomicBoolean firstL2Check = new AtomicBoolean(true);

        when(redisRouteCache.get("Sf503A01")).thenAnswer(invocation -> {
            if (firstL2Check.compareAndSet(true, false)) {
                l2CheckEntered.countDown();
                assertThat(releaseL2Check.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return Optional.empty();
        });
        when(routeDistributedLock.tryAcquire("Sf503A01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-sf-503-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-sf-503-2"));
        RouteSnapshot recoveredSnapshot = new RouteSnapshot(
                80L, 90L, "Sf503A01", "wechat", "https://example.com/recovered-after-503",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(mockedMapper.selectByShortCode("Sf503A01")).thenReturn(recoveredSnapshot);

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try (RouteDbBacksourceLimiter.Permit held = realLimiter.tryAcquire("HoldSf01").orElseThrow()) {
            List<Future<RedirectTarget>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    allReady.countDown();
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return service.resolve("Sf503A01");
                }));
            }

            assertThat(allReady.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();

            assertThat(l2CheckEntered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced")
                    .counter()
                    .count() == concurrency - 1);

            releaseL2Check.countDown();

            for (Future<RedirectTarget> future : futures) {
                assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(RouteBacksourceOverloadedException.class);
            }

            verifyNoInteractions(mockedMapper);
            verify(redisRouteCache, never()).put(any());
            verify(routeDistributedLock).release("Sf503A01", "tok-sf-503-1");
            assertThat(realLocalCache.lookup("Sf503A01").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "rejected").counter().count()).isEqualTo(1.0);
        } finally {
            startGate.countDown();
            releaseL2Check.countDown();
            executor.shutdownNow();
        }

        // 许可释放后，由于 Singleflight 已在 finally 中清理失败的 Future，后续请求必须能够正常回源并成功返回
        RedirectTarget recovered = service.resolve("Sf503A01");
        assertThat(recovered).isEqualTo(new RedirectTarget(
                80L, 90L, "Sf503A01", "wechat", "https://example.com/recovered-after-503"
        ));
        verify(mockedMapper, times(1)).selectByShortCode("Sf503A01");
        verify(redisRouteCache, times(1)).putIfUnchanged(recoveredSnapshot, 0L);
        verify(routeDistributedLock).release("Sf503A01", "tok-sf-503-2");
        assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
        assertThat(realLimiter.inFlight()).isZero();
        assertThat(realLimiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void staleHitReturnsImmediatelyAndCoalescesConcurrentAsyncRefreshUpdatingL1ToFresh() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Ticker fakeTicker = fakeNanos::get;
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 5, 4, 256),
                meterRegistry,
                fakeTicker,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                mockedBloom,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "StaleA01", "douyin", "https://example.com/v1-stale",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot refreshedSnapshot = new RouteSnapshot(
                10L, 20L, "StaleA01", "douyin", "https://example.com/v2-fresh",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();
        when(redisRouteCache.get("StaleA01")).thenReturn(Optional.of(refreshedSnapshot));

        // 推进至 30s 逻辑过期，但仍在 330s 物理 TTL 内
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        // 连续 3 次请求均立刻 0ms 返回陈旧快照，且仅提交 1 个去重后台刷新任务（其余 2 次 coalesced）
        assertThat(service.resolve("StaleA01").targetUrl()).isEqualTo("https://example.com/v1-stale");
        assertThat(service.resolve("StaleA01").targetUrl()).isEqualTo("https://example.com/v1-stale");
        assertThat(service.resolve("StaleA01").targetUrl()).isEqualTo("https://example.com/v1-stale");

        assertThat(pendingRefreshTasks).hasSize(1);
        verifyNoInteractions(mockedBloom, mockedMapper);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "stale_hit").counter().count()).isEqualTo(3.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "coalesced").counter().count()).isEqualTo(2.0);

        // 执行唯一的后台刷新任务：直接走 L2 刷新 L1（跳过布隆过滤与 DB），不记录任何点击
        pendingRefreshTasks.poll().run();

        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isZero();
        verify(redisRouteCache, times(1)).get("StaleA01");
        verifyNoInteractions(mockedBloom, routeDistributedLock, mockedMapper);

        // 刷新完成后再次请求，立即 FRESH_HIT 返回最新 v2 链接且 0 次触碰 Redis/DB
        RedirectTarget freshTarget = service.resolve("StaleA01");
        assertThat(freshTarget.targetUrl()).isEqualTo("https://example.com/v2-fresh");
        assertThat(pendingRefreshTasks).isEmpty();
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        verify(redisRouteCache, times(1)).get("StaleA01");
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleHitSkipsAsyncRefreshWithZeroRedisAndDbCallsWhenCircuitBreakerIsOpenAndRecoversAfterOpenDuration() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        JsonMapper jsonMapper = JsonMapper.builder().build();

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        Ticker fakeTicker = fakeNanos::get;
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeTicker,
                max -> 0L
        );
        RouteBloomFilter realBloomFilter = new RouteBloomFilter(
                redisTemplate,
                new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                realCircuitBreaker,
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                redisTemplate,
                jsonMapper,
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                realCircuitBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                redisTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                realCircuitBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                realBloomFilter,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                realLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "CbStal01", "wechat", "https://example.com/stale-during-outage",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot recoveredSnapshot = new RouteSnapshot(
                10L, 20L, "CbStal01", "wechat", "https://example.com/recovered-after-outage",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();

        // 推进 30s 进入逻辑过期窗口，并触发 Redis 熔断器打开
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());
        realCircuitBreaker.onFailure(realCircuitBreaker.tryAcquirePermission());
        assertThat(realCircuitBreaker.isOpen()).isTrue();

        // 熔断打开期间命中 L1 陈旧条目：立刻返回 302、0 次 Redis 调用、0 次 DB 调用、不提交后台刷新任务
        RedirectTarget servedStale = service.resolve("CbStal01");
        assertThat(servedStale.targetUrl()).isEqualTo("https://example.com/stale-during-outage");
        assertThat(pendingRefreshTasks).isEmpty();
        verifyNoInteractions(redisTemplate, mockedMapper);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "stale_hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "skipped_circuit_open").counter().count()).isEqualTo(1.0);

        // 推进 10s 越过 openDuration 冷却窗口：isOpen() 变为 false，后台刷新可以自然触发半开恢复探测
        fakeNanos.addAndGet(Duration.ofSeconds(10).toNanos());
        assertThat(realCircuitBreaker.isOpen()).isFalse();
        when(valueOps.get("cl:route:CbStal01")).thenReturn(jsonMapper.writeValueAsString(recoveredSnapshot));

        assertThat(service.resolve("CbStal01").targetUrl()).isEqualTo("https://example.com/stale-during-outage");
        assertThat(pendingRefreshTasks).hasSize(1);
        pendingRefreshTasks.poll().run();

        assertThat(realCircuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isZero();
        assertThat(service.resolve("CbStal01").targetUrl()).isEqualTo("https://example.com/recovered-after-outage");
        verifyNoInteractions(mockedMapper);
    }

    @Test
    void staleHitSkipsQueuedRefreshInsideWorkerWhenCircuitBreakerOpensBeforeExecution() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                fakeNanos::get
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "CbQue001", "douyin", "https://example.com/stale-queued",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        // 入队时熔断器尚闭合
        assertThat(service.resolve("CbQue001").targetUrl()).isEqualTo("https://example.com/stale-queued");
        assertThat(pendingRefreshTasks).hasSize(1);

        // 任务等待执行期间熔断器打开 -> 后台线程启动前再次短路并清理 refreshInFlight
        realCircuitBreaker.onFailure(realCircuitBreaker.tryAcquirePermission());
        pendingRefreshTasks.poll().run();

        verifyNoInteractions(redisRouteCache, routeDistributedLock, mockedMapper);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "skipped_circuit_open").counter().count()).isEqualTo(1.0);

        // 冷却窗口结束后 refreshInFlight 已释放，新请求可以正常提交刷新而非 coalesced
        fakeNanos.addAndGet(Duration.ofSeconds(10).toNanos());
        assertThat(service.resolve("CbQue001").targetUrl()).isEqualTo("https://example.com/stale-queued");
        assertThat(pendingRefreshTasks).hasSize(1);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "coalesced").counter().count()).isZero();
    }

    @Test
    void staleHitPreservesStaleEntryAndCleansUpInFlightWhenBackgroundRefreshHitsOverloadOrDbFailure() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                realLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "FailSt01", "wechat", "https://example.com/stale-preserved",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        when(redisRouteCache.get("FailSt01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("FailSt01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-bg-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-bg-2"));

        // 场景 1：后台刷新触发 RouteBacksourceOverloadedException（503 过载）
        assertThat(service.resolve("FailSt01").targetUrl()).isEqualTo("https://example.com/stale-preserved");
        assertThat(pendingRefreshTasks).hasSize(1);
        try (RouteDbBacksourceLimiter.Permit ignored = realLimiter.tryAcquire("HoldBg01").orElseThrow()) {
            pendingRefreshTasks.poll().run();
        }
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "failed").counter().count()).isEqualTo(1.0);
        // 过载后陈旧条目完整保留，refreshInFlight 已释放，下一次请求仍 302 且重新提交刷新任务
        assertThat(service.resolve("FailSt01").targetUrl()).isEqualTo("https://example.com/stale-preserved");
        assertThat(pendingRefreshTasks).hasSize(1);

        // 场景 2：后台刷新触发底层数据库 RuntimeException
        when(mockedMapper.selectByShortCode("FailSt01")).thenThrow(new IllegalStateException("MySQL read timeout"));
        pendingRefreshTasks.poll().run();

        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "failed").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "coalesced").counter().count()).isZero();
        // 异常后陈旧条目依然保留在 L1 中，后续调用仍可直接返回 302 并再次触发刷新
        assertThat(service.resolve("FailSt01").targetUrl()).isEqualTo("https://example.com/stale-preserved");
        assertThat(pendingRefreshTasks).hasSize(1);
        verify(routeDistributedLock).release("FailSt01", "tok-bg-1");
        verify(routeDistributedLock).release("FailSt01", "tok-bg-2");
    }

    @Test
    void staleHitHandlesRejectedExecutionQueueFullWithoutFailingCallerAndCleansUpInFlight() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        AtomicInteger submitAttempt = new AtomicInteger(0);
        Queue<Runnable> acceptedTasks = new ArrayDeque<>();
        Executor rejectingThenAcceptingExecutor = task -> {
            int attempt = submitAttempt.incrementAndGet();
            if (attempt == 1) {
                throw new RejectedExecutionException("refresh queue full");
            }
            if (attempt == 2) {
                throw new IllegalStateException("unexpected executor error");
            }
            acceptedTasks.add(task);
        };

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                rejectingThenAcceptingExecutor,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "QueueF01", "douyin", "https://example.com/stale-queue-full",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot freshSnapshot = new RouteSnapshot(
                10L, 20L, "QueueF01", "douyin", "https://example.com/fresh-after-reject",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();
        when(redisRouteCache.get("QueueF01")).thenReturn(Optional.of(freshSnapshot));
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        // 第 1 次提交触发队列满拒绝：调用方仍正常拿 302，指标记录 rejected_queue_full，且 refreshInFlight 已清理
        assertThat(service.resolve("QueueF01").targetUrl()).isEqualTo("https://example.com/stale-queue-full");
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "rejected_queue_full").counter().count()).isEqualTo(1.0);

        // 第 2 次提交触发未知提交异常：调用方仍正常拿 302，指标记录 failed，且 refreshInFlight 已清理
        assertThat(service.resolve("QueueF01").targetUrl()).isEqualTo("https://example.com/stale-queue-full");
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "failed").counter().count()).isEqualTo(1.0);

        // 第 3 次提交恢复可用：未被卡在 coalesced，成功执行刷新并更新为新鲜条目
        assertThat(service.resolve("QueueF01").targetUrl()).isEqualTo("https://example.com/stale-queue-full");
        assertThat(acceptedTasks).hasSize(1);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "coalesced").counter().count()).isZero();

        acceptedTasks.poll().run();
        assertThat(service.resolve("QueueF01").targetUrl()).isEqualTo("https://example.com/fresh-after-reject");
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isZero();
    }

    @Test
    void writeEvictDuringInFlightAsyncRefreshPreventsResurrectingInvalidatedRoute() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot oldActive = new RouteSnapshot(
                10L, 20L, "EvRf0001", "wechat", "https://example.com/active-before-pause",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot pausedLatest = new RouteSnapshot(
                10L, 20L, "EvRf0001", "wechat", "https://example.com/active-before-pause",
                "PAUSED", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(oldActive, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        // 1. 读请求命中 STALE_HIT 并入队后台刷新（此时采样了失效前代次）
        assertThat(service.resolve("EvRf0001").targetUrl()).isEqualTo("https://example.com/active-before-pause");
        assertThat(pendingRefreshTasks).hasSize(1);

        // 2. 写事务提交暂停短链并触发 L1 硬失效（推进 invalidationGeneration）
        realLocalCache.evict("EvRf0001");

        // 3. 在途后台刷新拿到旧的 ACTIVE 快照并尝试写回 L1：必须被 putIfUnchanged 拒绝且记录 backfill.skipped 与 discarded（而非 success）
        when(redisRouteCache.get("EvRf0001"))
                .thenReturn(Optional.of(oldActive))
                .thenReturn(Optional.empty());
        pendingRefreshTasks.poll().run();

        assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isZero();
        assertThat(realLocalCache.lookup("EvRf0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        // 4. 后续请求 L1 MISS 回源读到最新 PAUSED 状态，返回 410，绝不复活旧 ACTIVE 条目
        when(routeDistributedLock.tryAcquire("EvRf0001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-evrf-1"));
        when(mockedMapper.selectByShortCode("EvRf0001")).thenReturn(pausedLatest);

        assertThatThrownBy(() -> service.resolve("EvRf0001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                        .isEqualTo("TRACKING_LINK_PAUSED"));
    }

    @Test
    void batchEvictAllDuringInFlightDatabaseAsyncRefreshRecordsDiscardedInsteadOfSuccess() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot oldActive = new RouteSnapshot(
                10L, 20L, "EvDb0001", "wechat", "https://example.com/active-before-batch-evict",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(oldActive, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        // STALE_HIT 触发异步刷新并采样失效前代次
        assertThat(service.resolve("EvDb0001").targetUrl()).isEqualTo("https://example.com/active-before-batch-evict");
        assertThat(pendingRefreshTasks).hasSize(1);

        // 后台刷新回源 MySQL 期间发生批量 evictAll
        when(redisRouteCache.get("EvDb0001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("EvDb0001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-evdb-1"));
        when(mockedMapper.selectByShortCode("EvDb0001")).thenAnswer(invocation -> {
            realLocalCache.evictAll(List.of("EvDb0001", "EvDb0002"));
            return oldActive;
        });

        pendingRefreshTasks.poll().run();

        assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isZero();
        assertThat(realLocalCache.lookup("EvDb0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(redisRouteCache).recordBackfillSkipped();
        verify(routeDistributedLock).release("EvDb0001", "tok-evdb-1");
    }

    @Test
    void coalescedAsyncRefreshReportsDiscardedAfterEvictionAndSuccessWhenGenerationUnchanged() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        // 场景 1：STALE_HIT 排队刷新后发生 evict，前台请求先进入 singleflight 成为 leader，后台刷新 coalesced 后应记为 discarded
        RouteSnapshot v1 = new RouteSnapshot(
                10L, 20L, "SfEv0001", "wechat", "https://example.com/sf-evict-v1",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot v2 = new RouteSnapshot(
                10L, 20L, "SfEv0001", "wechat", "https://example.com/sf-evict-v2",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(v1, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        assertThat(service.resolve("SfEv0001").targetUrl()).isEqualTo("https://example.com/sf-evict-v1");
        assertThat(pendingRefreshTasks).hasSize(1);
        Runnable evictedRefreshTask = pendingRefreshTasks.poll();

        realLocalCache.evict("SfEv0001");

        CountDownLatch leaderEntered1 = new CountDownLatch(1);
        CountDownLatch releaseLeader1 = new CountDownLatch(1);
        when(redisRouteCache.get("SfEv0001")).thenAnswer(invocation -> {
            leaderEntered1.countDown();
            assertThat(releaseLeader1.await(5, TimeUnit.SECONDS)).isTrue();
            return Optional.of(v2);
        });

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<RedirectTarget> fg1 = executor.submit(() -> service.resolve("SfEv0001"));
            assertThat(leaderEntered1.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> bg1 = executor.submit(evictedRefreshTask);
            awaitUntil(() -> meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter().count() == 1.0);

            releaseLeader1.countDown();
            assertThat(fg1.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/sf-evict-v2");
            bg1.get(5, TimeUnit.SECONDS);

            assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                    .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                    .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isZero();
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isZero();

            // 场景 2：无写失效，物理过期后前台请求进入 singleflight，后台刷新 coalesced 且代次未变，应记为 success
            RouteSnapshot s1 = new RouteSnapshot(
                    11L, 21L, "SfOk0001", "douyin", "https://example.com/sf-ok-v1",
                    "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
            );
            RouteSnapshot s2 = new RouteSnapshot(
                    11L, 21L, "SfOk0001", "douyin", "https://example.com/sf-ok-v2",
                    "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
            );
            assertThat(realLocalCache.putIfUnchanged(s1, realLocalCache.currentInvalidationGeneration())).isTrue();
            fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

            assertThat(service.resolve("SfOk0001").targetUrl()).isEqualTo("https://example.com/sf-ok-v1");
            assertThat(pendingRefreshTasks).hasSize(1);
            Runnable physicalExpiredRefreshTask = pendingRefreshTasks.poll();

            // 推进超过物理 TTL（330s），使前台请求发生 L1 MISS 而未触发写失效
            fakeNanos.addAndGet(Duration.ofSeconds(301).toNanos());

            CountDownLatch leaderEntered2 = new CountDownLatch(1);
            CountDownLatch releaseLeader2 = new CountDownLatch(1);
            when(redisRouteCache.get("SfOk0001")).thenAnswer(invocation -> {
                leaderEntered2.countDown();
                assertThat(releaseLeader2.await(5, TimeUnit.SECONDS)).isTrue();
                return Optional.of(s2);
            });

            Future<RedirectTarget> fg2 = executor.submit(() -> service.resolve("SfOk0001"));
            assertThat(leaderEntered2.await(5, TimeUnit.SECONDS)).isTrue();

            Future<?> bg2 = executor.submit(physicalExpiredRefreshTask);
            awaitUntil(() -> meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter().count() == 2.0);

            releaseLeader2.countDown();
            assertThat(fg2.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/sf-ok-v2");
            bg2.get(5, TimeUnit.SECONDS);

            assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                    .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                    .tag(RedirectServiceImpl.RESULT_TAG, "success").counter().count()).isEqualTo(1.0);
        } finally {
            releaseLeader1.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void backgroundRefreshEvictsPhantomStaleEntryWhenRouteIsDeleted() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(0L);
        Queue<Runnable> pendingRefreshTasks = new ArrayDeque<>();

        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realCircuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                realCircuitBreaker,
                pendingRefreshTasks::add,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleSnapshot = new RouteSnapshot(
                10L, 20L, "DelSt001", "douyin", "https://example.com/soon-deleted",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(staleSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());

        when(redisRouteCache.get("DelSt001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("DelSt001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-del-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-del-2"));
        when(mockedMapper.selectByShortCode("DelSt001")).thenReturn(null);

        // STALE_HIT 返回陈旧 302 并排队刷新
        assertThat(service.resolve("DelSt001").targetUrl()).isEqualTo("https://example.com/soon-deleted");
        assertThat(pendingRefreshTasks).hasSize(1);

        // 后台刷新查不到该短码 -> 主动硬删除 L1 幽灵陈旧条目并记录 evicted 指标
        pendingRefreshTasks.poll().run();

        assertThat(meterRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                .tag(RedirectServiceImpl.RESULT_TAG, "evicted").counter().count()).isEqualTo(1.0);
        assertThat(realLocalCache.lookup("DelSt001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        // 后续请求直接 MISS -> 404，不再返回幽灵陈旧跳转
        assertThatThrownBy(() -> service.resolve("DelSt001"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verify(routeDistributedLock).release("DelSt001", "tok-del-1");
        verify(routeDistributedLock).release("DelSt001", "tok-del-2");
    }

    @Test
    void hardEvictAlwaysWinsOverStaleFallbackEvenWhenRedisCircuitBreakerIsOpen() {
        StringRedisTemplate untouchedTemplate = mock(StringRedisTemplate.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        AtomicLong fakeNanos = new AtomicLong(1_000_000_000L);

        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 2),
                meterRegistry,
                fakeNanos::get
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry,
                fakeNanos::get,
                max -> 0L
        );
        RouteBloomFilter realBloomFilter = new RouteBloomFilter(
                untouchedTemplate,
                new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000),
                openBreaker,
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                untouchedTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                openBreaker,
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                untouchedTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                openBreaker,
                meterRegistry
        );
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                realBloomFilter,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                realLimiter,
                openBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot activeSnapshot = new RouteSnapshot(
                10L, 20L, "HardEv01", "wechat", "https://example.com/active-before-disable",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot disabledSnapshot = new RouteSnapshot(
                10L, 20L, "HardEv01", "wechat", "https://example.com/active-before-disable",
                "DISABLED", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        assertThat(realLocalCache.putIfUnchanged(activeSnapshot, realLocalCache.currentInvalidationGeneration())).isTrue();

        // 进入逻辑过期陈旧窗口并打开 Redis 熔断器
        fakeNanos.addAndGet(Duration.ofSeconds(30).toNanos());
        openBreaker.onFailure(openBreaker.tryAcquirePermission());
        assertThat(openBreaker.isOpen()).isTrue();

        // 失效前：陈旧条目正常兜底 302
        assertThat(service.resolve("HardEv01").targetUrl()).isEqualTo("https://example.com/active-before-disable");
        verifyNoInteractions(untouchedTemplate, mockedMapper);

        // 写路径禁用短链触发硬失效：即便 Redis 熔断器仍处于 OPEN，后续请求也绝不能命中 STALE_HIT
        realLocalCache.evict("HardEv01");
        when(mockedMapper.selectByShortCode("HardEv01")).thenReturn(disabledSnapshot);

        assertThatThrownBy(() -> service.resolve("HardEv01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                        .isEqualTo("TRACKING_LINK_DISABLED"));

        verifyNoInteractions(untouchedTemplate);
        verify(mockedMapper, times(1)).selectByShortCode("HardEv01");
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "stale_hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "miss").counter().count()).isEqualTo(1.0);
    }

    @Test
    void concurrentLinkDisableDuringSuspendedDbMissLoaderDoesNotResurrectStaleActiveRouteInL2OrL1() throws Exception {
        Map<String, String> sharedRedisStore = new ConcurrentHashMap<>();
        StringRedisTemplate statefulRedis = createStatefulRedisTemplate(sharedRedisStore);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                statefulRedis,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 0),
                realBreaker,
                meterRegistry
        );
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        RouteCacheInvalidationListener invalidationListener = new RouteCacheInvalidationListener(
                mockedTrackingLinkService,
                realRedisCache,
                realLocalCache
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                realRedisCache,
                realSingleflight,
                routeDistributedLock,
                realLimiter,
                realBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleActive = new RouteSnapshot(
                10L, 20L, "DisRc001", "wechat", "https://example.com/stale-active",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot disabledCommitted = new RouteSnapshot(
                10L, 20L, "DisRc001", "wechat", "https://example.com/stale-active",
                "DISABLED", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );

        CountDownLatch dbReadCompleted = new CountDownLatch(1);
        CountDownLatch resumeThreadA = new CountDownLatch(1);
        AtomicReference<RouteSnapshot> dbRow = new AtomicReference<>(staleActive);

        when(routeDistributedLock.tryAcquire("DisRc001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-dis-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-dis-2"));
        when(mockedMapper.selectByShortCode("DisRc001")).thenAnswer(invocation -> {
            RouteSnapshot observed = dbRow.get();
            if (observed == staleActive) {
                dbReadCompleted.countDown();
                assertThat(resumeThreadA.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return observed;
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // 1. Thread A misses L1 & L2, reads ACTIVE from MySQL, and suspends before cache backfill
            Future<RedirectTarget> threadAFuture = executor.submit(() -> service.resolve("DisRc001"));
            assertThat(dbReadCompleted.await(5, TimeUnit.SECONDS)).isTrue();

            // 2. Thread B commits PATCH DISABLED (without bumping banVersion) and triggers AFTER_COMMIT eviction
            dbRow.set(disabledCommitted);
            invalidationListener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(20L, "DisRc001"));

            // 3. Thread A resumes and finishes; stale ACTIVE MUST NOT be written into Redis L2 or Caffeine L1
            resumeThreadA.countDown();
            assertThat(threadAFuture.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/stale-active");

            assertThat(realRedisCache.get("DisRc001")).isEmpty();
            assertThat(realLocalCache.lookup("DisRc001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(RedisRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 4. Subsequent request MUST observe DISABLED (410), never stale 302
            assertThatThrownBy(() -> service.resolve("DisRc001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("TRACKING_LINK_DISABLED"));
            assertThat(realRedisCache.get("DisRc001")).contains(disabledCommitted);
        } finally {
            resumeThreadA.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentCampaignPauseDuringSuspendedDbMissLoaderDoesNotResurrectStaleActiveRouteInL2OrL1() throws Exception {
        Map<String, String> sharedRedisStore = new ConcurrentHashMap<>();
        StringRedisTemplate statefulRedis = createStatefulRedisTemplate(sharedRedisStore);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry
        );
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                statefulRedis,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 0),
                realBreaker,
                meterRegistry
        );
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        when(mockedTrackingLinkService.listShortCodesByCampaignId(77L)).thenReturn(List.of("PauRc001", "PauRc002"));
        RouteCacheInvalidationListener invalidationListener = new RouteCacheInvalidationListener(
                mockedTrackingLinkService,
                realRedisCache,
                realLocalCache
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                meterRegistry
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                realRedisCache,
                realSingleflight,
                routeDistributedLock,
                realLimiter,
                realBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot staleActive = new RouteSnapshot(
                77L, 177L, "PauRc001", "douyin", "https://example.com/campaign-active",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot pausedCommitted = new RouteSnapshot(
                77L, 177L, "PauRc001", "douyin", "https://example.com/campaign-active",
                "ACTIVE", "PAUSED", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );

        CountDownLatch dbReadCompleted = new CountDownLatch(1);
        CountDownLatch resumeThreadA = new CountDownLatch(1);
        AtomicReference<RouteSnapshot> dbRow = new AtomicReference<>(staleActive);

        when(routeDistributedLock.tryAcquire("PauRc001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-pau-rc-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-pau-rc-2"));
        when(mockedMapper.selectByShortCode("PauRc001")).thenAnswer(invocation -> {
            RouteSnapshot observed = dbRow.get();
            if (observed == staleActive) {
                dbReadCompleted.countDown();
                assertThat(resumeThreadA.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return observed;
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RedirectTarget> threadAFuture = executor.submit(() -> service.resolve("PauRc001"));
            assertThat(dbReadCompleted.await(5, TimeUnit.SECONDS)).isTrue();

            // Thread B commits PUT PAUSED (campaign update -> evictAll)
            dbRow.set(pausedCommitted);
            invalidationListener.onCampaignUpdated(new CampaignUpdatedEvent(77L));

            resumeThreadA.countDown();
            assertThat(threadAFuture.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/campaign-active");

            // Neither Redis L2 nor Caffeine L1 retains the stale ACTIVE route
            assertThat(realRedisCache.get("PauRc001")).isEmpty();
            assertThat(realLocalCache.lookup("PauRc001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(meterRegistry.get(RedisRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // Next request observes PAUSED (410), not 302
            assertThatThrownBy(() -> service.resolve("PauRc001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("CAMPAIGN_PAUSED"));
            assertThat(realRedisCache.get("PauRc001")).contains(pausedCommitted);
        } finally {
            resumeThreadA.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void crossNodeInvalidationPreventsSuspendedRemoteDbMissLoaderFromResurrectingStaleRouteInSharedL2OrLocalL1() throws Exception {
        Map<String, String> sharedRedisStore = new ConcurrentHashMap<>();
        StringRedisTemplate sharedRedis = createStatefulRedisTemplate(sharedRedisStore);

        // Node 1: serves redirect requests and suspends during DB miss load
        SimpleMeterRegistry node1Registry = new SimpleMeterRegistry();
        RedisCircuitBreaker node1Breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                node1Registry
        );
        LocalRouteCache node1LocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                node1Registry
        );
        RedisRouteCache node1RedisCache = new RedisRouteCache(
                sharedRedis,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 0),
                node1Breaker,
                node1Registry
        );

        // Node 2: commits PATCH DISABLED / PUT PAUSED and evicts shared Redis L2 + Node 2's own L1
        SimpleMeterRegistry node2Registry = new SimpleMeterRegistry();
        RedisCircuitBreaker node2Breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                node2Registry
        );
        LocalRouteCache node2LocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                node2Registry
        );
        RedisRouteCache node2RedisCache = new RedisRouteCache(
                sharedRedis,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 0),
                node2Breaker,
                node2Registry
        );
        RouteCacheInvalidationListener node2Listener = new RouteCacheInvalidationListener(
                mock(TrackingLinkService.class),
                node2RedisCache,
                node2LocalCache
        );

        RouteSnapshotMapper sharedMapper = mock(RouteSnapshotMapper.class);
        RouteDbBacksourceLimiter node1Limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                node1Registry
        );
        RouteDbBacksourceLimiter node2Limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                node2Registry
        );
        RedirectService node1Service = new RedirectServiceImpl(
                sharedMapper,
                node1LocalCache,
                routeBloomFilter,
                node1RedisCache,
                new RouteSingleflight(new SingleflightProperties(true), node1Registry),
                routeDistributedLock,
                node1Limiter,
                node1Breaker,
                Runnable::run,
                node1Registry,
                FIXED_CLOCK
        );
        RedirectService node2Service = new RedirectServiceImpl(
                sharedMapper,
                node2LocalCache,
                routeBloomFilter,
                node2RedisCache,
                new RouteSingleflight(new SingleflightProperties(true), node2Registry),
                routeDistributedLock,
                node2Limiter,
                node2Breaker,
                Runnable::run,
                node2Registry,
                FIXED_CLOCK
        );

        RouteSnapshot staleActive = new RouteSnapshot(
                88L, 188L, "XNode001", "wechat", "https://example.com/cross-node-active",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshot disabledCommitted = new RouteSnapshot(
                88L, 188L, "XNode001", "wechat", "https://example.com/cross-node-active",
                "DISABLED", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );

        CountDownLatch dbReadCompleted = new CountDownLatch(1);
        CountDownLatch resumeNode1 = new CountDownLatch(1);
        AtomicReference<RouteSnapshot> dbRow = new AtomicReference<>(staleActive);

        when(routeDistributedLock.tryAcquire("XNode001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-xnode-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-xnode-2"));
        when(sharedMapper.selectByShortCode("XNode001")).thenAnswer(invocation -> {
            RouteSnapshot observed = dbRow.get();
            if (observed == staleActive) {
                dbReadCompleted.countDown();
                assertThat(resumeNode1.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return observed;
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // 1. Node 1 misses L1 & L2, samples Redis inv version=0, reads ACTIVE from DB, and pauses
            Future<RedirectTarget> node1Future = executor.submit(() -> node1Service.resolve("XNode001"));
            assertThat(dbReadCompleted.await(5, TimeUnit.SECONDS)).isTrue();

            // 2. Node 2 commits DISABLED and runs AFTER_COMMIT eviction on shared Redis L2 + Node 2's L1
            //    (Node 1's local invalidationGeneration remains 0!)
            dbRow.set(disabledCommitted);
            node2Listener.onTrackingLinkStatusUpdated(new TrackingLinkStatusUpdatedEvent(188L, "XNode001"));
            assertThat(node1LocalCache.currentInvalidationGeneration()).isZero();

            // 3. Node 1 resumes: Lua CAS detects Redis inv version advanced -> skips BOTH shared L2 and Node 1 L1
            resumeNode1.countDown();
            assertThat(node1Future.get(5, TimeUnit.SECONDS).targetUrl()).isEqualTo("https://example.com/cross-node-active");

            assertThat(node1RedisCache.get("XNode001")).isEmpty();
            assertThat(node2RedisCache.get("XNode001")).isEmpty();
            assertThat(node1LocalCache.lookup("XNode001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(node1Registry.get(RedisRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 4. Subsequent requests on BOTH Node 1 and Node 2 observe DISABLED (410), never stale 302
            assertThatThrownBy(() -> node1Service.resolve("XNode001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("TRACKING_LINK_DISABLED"));
            assertThatThrownBy(() -> node2Service.resolve("XNode001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("TRACKING_LINK_DISABLED"));
        } finally {
            resumeNode1.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void failsOpenAndStillPopulatesL1WhenL2InvalidationVersionReadReturnsEmptyDueToRedisError() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30, true, 300, 0, 4, 256),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realLocalCache,
                routeBloomFilter,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                sharedCircuitBreaker,
                Runnable::run,
                meterRegistry,
                FIXED_CLOCK
        );

        RouteSnapshot activeSnapshot = new RouteSnapshot(
                90L, 190L, "FailOp01", "weibo", "https://example.com/fail-open-ok",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(redisRouteCache.get("FailOp01")).thenReturn(Optional.empty());
        when(redisRouteCache.currentInvalidationVersion("FailOp01")).thenReturn(OptionalLong.empty());
        when(routeDistributedLock.tryAcquire("FailOp01")).thenReturn(RouteDistributedLock.LockAttempt.error());
        when(mockedMapper.selectByShortCode("FailOp01")).thenReturn(activeSnapshot);

        assertThat(service.resolve("FailOp01").targetUrl()).isEqualTo("https://example.com/fail-open-ok");
        verify(redisRouteCache, never()).put(any());
        verify(redisRouteCache, never()).putIfUnchanged(any(), anyLong());
        assertThat(realLocalCache.lookup("FailOp01").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
    }

    @SuppressWarnings("unchecked")
    private static StringRedisTemplate createStatefulRedisTemplate(Map<String, String> store) {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        Object redisLock = new Object();
        lenient().when(template.opsForValue()).thenReturn(valueOps);
        lenient().when(valueOps.get(anyString())).thenAnswer(invocation -> {
            synchronized (redisLock) {
                return store.get(invocation.getArgument(0));
            }
        });
        lenient().doAnswer(invocation -> {
            synchronized (redisLock) {
                store.put(invocation.getArgument(0), invocation.getArgument(1));
                return null;
            }
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        lenient().when(template.execute(any(RedisScript.class), anyList(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    List<String> keys = invocation.getArgument(1);
                    long minVersion = Long.parseLong(invocation.getArgument(3));
                    synchronized (redisLock) {
                        long evicted = 0L;
                        for (int i = 0; i < keys.size(); i += 2) {
                            store.remove(keys.get(i));
                            String raw = store.get(keys.get(i + 1));
                            long current = raw == null ? 0L : Long.parseLong(raw);
                            long nextVersion = Math.max(current + 1L, minVersion);
                            store.put(keys.get(i + 1), String.valueOf(nextVersion));
                            evicted++;
                        }
                        return evicted;
                    }
                });
        lenient().when(template.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    List<String> keys = invocation.getArgument(1);
                    String payload = invocation.getArgument(2);
                    long expected = Long.parseLong(invocation.getArgument(4));
                    synchronized (redisLock) {
                        String raw = store.get(keys.get(1));
                        long current = raw == null ? 0L : Long.parseLong(raw);
                        if (current != expected) {
                            return 0L;
                        }
                        store.put(keys.get(0), payload);
                        return 1L;
                    }
                });
        return template;
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadlineNanos) {
                throw new AssertionError("Timed out waiting for concurrent test condition");
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
        }
    }
}
