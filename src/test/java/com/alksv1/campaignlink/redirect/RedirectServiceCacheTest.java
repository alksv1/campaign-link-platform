package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.campaign.service.impl.CampaignServiceImpl;
import com.alksv1.campaignlink.redirect.cache.DistributedLockProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import com.alksv1.campaignlink.trackinglink.service.impl.TrackingLinkServiceImpl;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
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
    private TrackingLinkMapper trackingLinkMapper;

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private ShortCodeGenerator shortCodeGenerator;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private LocalRouteCache localRouteCache;

    @Mock
    private RedisRouteCache redisRouteCache;

    @Mock
    private RouteDistributedLock routeDistributedLock;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private CampaignService campaignService;
    private TrackingLinkService trackingLinkService;
    private RouteSingleflight routeSingleflight;
    private List<Long> recordedBackoffWaits;
    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        campaignService = new CampaignServiceImpl(campaignMapper, eventPublisher);
        trackingLinkService = new TrackingLinkServiceImpl(
                trackingLinkMapper, campaignService, shortCodeGenerator, transactionManager, eventPublisher
        );
        routeSingleflight = new RouteSingleflight(new SingleflightProperties(true), new SimpleMeterRegistry());
        recordedBackoffWaits = new ArrayList<>();
        redirectService = new RedirectServiceImpl(
                trackingLinkService,
                campaignService,
                localRouteCache,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );
    }

    @Test
    void servesActiveRedirectFromL1CacheWithZeroRedisAndZeroServiceCalls() {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                localRouteCache,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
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
        when(localRouteCache.get("L1Hit001")).thenReturn(Optional.of(cached));

        RedirectTarget target = service.resolve("L1Hit001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "L1Hit001", "douyin", "https://example.com/l1-cached-target"
        ));
        verifyNoInteractions(
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                redisRouteCache,
                mockedTrackingLinkService,
                mockedCampaignService
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void validatesLinkStatusInMemoryOnL1HitWithoutTouchingRedisOrServices(String linkStatus, String expectedCode) {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                localRouteCache,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Link01", "wechat", "https://example.com/blocked",
                linkStatus, "ACTIVE", null, null
        );
        when(localRouteCache.get("L1Link01")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> service.resolve("L1Link01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                redisRouteCache,
                mockedTrackingLinkService,
                mockedCampaignService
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
    void validatesCampaignStatusInMemoryOnL1HitWithoutTouchingRedisOrServices(String campaignStatus, String expectedCode) {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                localRouteCache,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Camp01", "wechat", "https://example.com/blocked",
                "ACTIVE", campaignStatus, null, null
        );
        when(localRouteCache.get("L1Camp01")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> service.resolve("L1Camp01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                redisRouteCache,
                mockedTrackingLinkService,
                mockedCampaignService
        );
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL1HitWithoutTouchingRedisOrServices() {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RouteSingleflight mockedRouteSingleflight = mock(RouteSingleflight.class);
        RouteDistributedLock mockedRouteDistributedLock = mock(RouteDistributedLock.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                localRouteCache,
                redisRouteCache,
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                FIXED_CLOCK
        );

        RouteSnapshot notStarted = new RouteSnapshot(
                10L, 20L, "L1Fut001", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1)
        );
        when(localRouteCache.get("L1Fut001")).thenReturn(Optional.of(notStarted));

        assertThatThrownBy(() -> service.resolve("L1Fut001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_NOT_STARTED"));

        RouteSnapshot expired = new RouteSnapshot(
                10L, 21L, "L1Exp001", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1)
        );
        when(localRouteCache.get("L1Exp001")).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> service.resolve("L1Exp001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_EXPIRED"));

        verifyNoInteractions(
                mockedRouteSingleflight,
                mockedRouteDistributedLock,
                redisRouteCache,
                mockedTrackingLinkService,
                mockedCampaignService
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
        when(localRouteCache.get("Hit00001")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(7L);
        when(redisRouteCache.get("Hit00001")).thenReturn(Optional.of(cached));

        RedirectTarget target = redirectService.resolve("Hit00001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "Hit00001", "douyin", "https://example.com/cached-target"
        ));
        verifyNoInteractions(routeDistributedLock, trackingLinkMapper, campaignMapper);
        InOrder order = inOrder(localRouteCache, redisRouteCache);
        order.verify(localRouteCache).get("Hit00001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Hit00001");
        order.verify(localRouteCache).putIfUnchanged(cached, 7L);
        verify(redisRouteCache, never()).put(any());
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
        when(localRouteCache.get("HitLink1")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(3L);
        when(redisRouteCache.get("HitLink1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitLink1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(routeDistributedLock, trackingLinkMapper, campaignMapper);
        verify(localRouteCache).putIfUnchanged(cached, 3L);
        verify(redisRouteCache, never()).put(any());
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
        when(localRouteCache.get("HitCamp1")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(5L);
        when(redisRouteCache.get("HitCamp1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitCamp1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(routeDistributedLock, trackingLinkMapper, campaignMapper);
        verify(localRouteCache).putIfUnchanged(cached, 5L);
        verify(redisRouteCache, never()).put(any());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL2HitWithoutTouchingDatabase() {
        RouteSnapshot notStarted = new RouteSnapshot(
                10L, 20L, "HitFut01", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1)
        );
        when(localRouteCache.get("HitFut01")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(2L);
        when(redisRouteCache.get("HitFut01")).thenReturn(Optional.of(notStarted));

        assertThatThrownBy(() -> redirectService.resolve("HitFut01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_NOT_STARTED"));

        RouteSnapshot expired = new RouteSnapshot(
                10L, 21L, "HitExp01", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1)
        );
        when(localRouteCache.get("HitExp01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("HitExp01")).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> redirectService.resolve("HitExp01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_EXPIRED"));

        verifyNoInteractions(routeDistributedLock, trackingLinkMapper, campaignMapper);
        verify(localRouteCache).putIfUnchanged(notStarted, 2L);
        verify(localRouteCache).putIfUnchanged(expired, 2L);
        verify(redisRouteCache, never()).put(any());
    }

    @Test
    void queriesDatabaseAndPopulatesBothL2AndL1CachesOnDoubleMiss() {
        when(localRouteCache.get("Miss0001")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(11L);
        when(redisRouteCache.get("Miss0001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Miss0001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-miss-1"));
        TrackingLink link = trackingLink(20L, 10L, "wechat", "Miss0001", "https://example.com/db-target", "ACTIVE");
        Campaign campaign = campaign(10L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
        when(trackingLinkMapper.selectByShortCode("Miss0001")).thenReturn(link);
        when(campaignMapper.selectById(10L)).thenReturn(campaign);

        RedirectTarget target = redirectService.resolve("Miss0001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "Miss0001", "wechat", "https://example.com/db-target"
        ));

        RouteSnapshot expectedSnapshot = new RouteSnapshot(
                10L, 20L, "Miss0001", "wechat", "https://example.com/db-target",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)
        );
        ArgumentCaptor<RouteSnapshot> l2Captor = ArgumentCaptor.forClass(RouteSnapshot.class);
        ArgumentCaptor<RouteSnapshot> l1Captor = ArgumentCaptor.forClass(RouteSnapshot.class);
        InOrder order = inOrder(localRouteCache, redisRouteCache, routeDistributedLock);
        order.verify(localRouteCache).get("Miss0001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Miss0001");
        order.verify(routeDistributedLock).tryAcquire("Miss0001");
        order.verify(localRouteCache).currentInvalidationGeneration();
        order.verify(redisRouteCache).get("Miss0001");
        order.verify(redisRouteCache).put(l2Captor.capture());
        order.verify(localRouteCache).putIfUnchanged(l1Captor.capture(), eq(11L));
        order.verify(routeDistributedLock).release("Miss0001", "tok-miss-1");
        assertThat(l2Captor.getValue()).isEqualTo(expectedSnapshot);
        assertThat(l1Captor.getValue()).isEqualTo(expectedSnapshot);
        assertThat(recordedBackoffWaits).isEmpty();
    }

    @Test
    void populatesBothL2AndL1CachesOnMissBeforeRunningSharedValidationForInactiveLink() {
        when(localRouteCache.get("MissPau1")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(9L);
        when(redisRouteCache.get("MissPau1")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("MissPau1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-pau-1"));
        TrackingLink link = trackingLink(21L, 11L, "douyin", "MissPau1", "https://example.com/paused", "PAUSED");
        Campaign campaign = campaign(11L, "ACTIVE", null, null);
        when(trackingLinkMapper.selectByShortCode("MissPau1")).thenReturn(link);
        when(campaignMapper.selectById(11L)).thenReturn(campaign);

        assertThatThrownBy(() -> redirectService.resolve("MissPau1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("TRACKING_LINK_PAUSED"));

        RouteSnapshot expected = new RouteSnapshot(
                11L, 21L, "MissPau1", "douyin", "https://example.com/paused",
                "PAUSED", "ACTIVE", null, null
        );
        verify(redisRouteCache).put(expected);
        verify(localRouteCache).putIfUnchanged(expected, 9L);
        verify(routeDistributedLock).release("MissPau1", "tok-pau-1");
    }

    @Test
    void doesNotPopulateL1OrL2CacheAndStillReleasesLockWhenShortCodeOrCampaignDoesNotExist() {
        when(localRouteCache.get("NoSuch01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("NoSuch01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("NoSuch01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-1"));
        when(trackingLinkMapper.selectByShortCode("NoSuch01")).thenReturn(null);

        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verifyNoInteractions(campaignMapper);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("NoSuch01", "tok-404-1");

        when(localRouteCache.get("AbCd1234")).thenReturn(Optional.empty());
        when(redisRouteCache.get("AbCd1234")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("AbCd1234"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-2"));
        when(trackingLinkMapper.selectByShortCode("AbCd1234"))
                .thenReturn(trackingLink(22L, 12L, "wechat", "abcd1234", "https://example.com/lower", "ACTIVE"));

        assertThatThrownBy(() -> redirectService.resolve("AbCd1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verifyNoInteractions(campaignMapper);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("AbCd1234", "tok-404-2");

        when(localRouteCache.get("Orphan01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("Orphan01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Orphan01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-3"));
        when(trackingLinkMapper.selectByShortCode("Orphan01"))
                .thenReturn(trackingLink(23L, 999L, "wechat", "Orphan01", "https://example.com/orphan", "ACTIVE"));
        when(campaignMapper.selectById(999L)).thenReturn(null);

        assertThatThrownBy(() -> redirectService.resolve("Orphan01"))
                .isInstanceOf(CampaignNotFoundException.class);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).putIfUnchanged(any(), anyLong());
        verify(routeDistributedLock).release("Orphan01", "tok-404-3");
    }

    @Test
    void servesFromL2DoubleCheckInsideDistributedLockWithZeroDatabaseReadsAndReleasesLock() {
        RouteSnapshot populatedByPeer = new RouteSnapshot(
                10L, 20L, "LockDc01", "douyin", "https://example.com/peer-populated",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(localRouteCache.get("LockDc01")).thenReturn(Optional.empty());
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
        verifyNoInteractions(trackingLinkMapper, campaignMapper);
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
        when(localRouteCache.get("ContHt01")).thenReturn(Optional.empty());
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
        verifyNoInteractions(trackingLinkMapper, campaignMapper);
        verify(localRouteCache).putIfUnchanged(populatedByPeer, 3L);
        verify(redisRouteCache, never()).put(any());
        verify(routeDistributedLock, times(2)).tryAcquire("ContHt01");
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void acquiresLockOnRetryAfterContentionAndLoadsFromDatabaseWithRelease() {
        when(localRouteCache.get("ContAcq1")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(10L, 11L, 12L);
        when(redisRouteCache.get("ContAcq1")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContAcq1"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-retry-1"));
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(trackingLinkMapper.selectByShortCode("ContAcq1"))
                .thenReturn(trackingLink(25L, 15L, "douyin", "ContAcq1", "https://example.com/retry-db", "ACTIVE"));
        when(campaignMapper.selectById(15L))
                .thenReturn(campaign(15L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)));

        RedirectTarget target = redirectService.resolve("ContAcq1");

        assertThat(target).isEqualTo(new RedirectTarget(
                15L, 25L, "ContAcq1", "douyin", "https://example.com/retry-db"
        ));
        assertThat(recordedBackoffWaits).containsExactly(30L);
        verify(trackingLinkMapper, times(1)).selectByShortCode("ContAcq1");
        verify(campaignMapper, times(1)).selectById(15L);
        verify(redisRouteCache, times(3)).get("ContAcq1");
        verify(redisRouteCache, times(1)).put(any());
        verify(localRouteCache).putIfUnchanged(any(), eq(12L));
        verify(routeDistributedLock).release("ContAcq1", "tok-retry-1");
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void fallsBackToDatabaseAndRecordsMetricWhenContentionRetriesExhausted() {
        when(localRouteCache.get("ContFb01")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(20L);
        when(redisRouteCache.get("ContFb01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContFb01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(3);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(trackingLinkMapper.selectByShortCode("ContFb01"))
                .thenReturn(trackingLink(26L, 16L, "wechat", "ContFb01", "https://example.com/fallback-db", "ACTIVE"));
        when(campaignMapper.selectById(16L))
                .thenReturn(campaign(16L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)));

        RedirectTarget target = redirectService.resolve("ContFb01");

        assertThat(target).isEqualTo(new RedirectTarget(
                16L, 26L, "ContFb01", "wechat", "https://example.com/fallback-db"
        ));
        assertThat(recordedBackoffWaits).containsExactly(30L, 30L, 30L);
        verify(routeDistributedLock, times(4)).tryAcquire("ContFb01");
        verify(routeDistributedLock, times(1)).recordFallback();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(trackingLinkMapper, times(1)).selectByShortCode("ContFb01");
        verify(campaignMapper, times(1)).selectById(16L);
        verify(redisRouteCache, times(1)).put(any());
        verify(localRouteCache, times(1)).putIfUnchanged(any(), eq(20L));
    }

    @Test
    void restoresInterruptFlagAndFallsBackToDatabaseImmediatelyWhenBackoffWaitIsInterrupted() {
        RedirectService interruptingService = new RedirectServiceImpl(
                trackingLinkService,
                campaignService,
                localRouteCache,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                FIXED_CLOCK,
                waitMs -> {
                    recordedBackoffWaits.add(waitMs);
                    throw new InterruptedException("simulated thread interrupt during backoff");
                }
        );

        when(localRouteCache.get("ContIn01")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(30L);
        when(redisRouteCache.get("ContIn01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContIn01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(trackingLinkMapper.selectByShortCode("ContIn01"))
                .thenReturn(trackingLink(27L, 17L, "weibo", "ContIn01", "https://example.com/interrupted-db", "ACTIVE"));
        when(campaignMapper.selectById(17L))
                .thenReturn(campaign(17L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)));

        try {
            RedirectTarget target = interruptingService.resolve("ContIn01");

            assertThat(target).isEqualTo(new RedirectTarget(
                    17L, 27L, "ContIn01", "weibo", "https://example.com/interrupted-db"
            ));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(recordedBackoffWaits).containsExactly(30L);
            verify(routeDistributedLock, times(1)).tryAcquire("ContIn01");
            verify(routeDistributedLock, never()).release(any(), any());
            verify(routeDistributedLock, never()).recordFallback();
            verify(trackingLinkMapper, times(1)).selectByShortCode("ContIn01");
        } finally {
            // 清理测试线程中断标记，避免污染同一线程执行的后续测试用例
            Thread.interrupted();
        }
    }

    @Test
    void fallsBackImmediatelyWithZeroBackoffWhenLockReturnsErrorOrBypassed() {
        when(localRouteCache.get("LockEr01")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(40L);
        when(redisRouteCache.get("LockEr01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("LockEr01"))
                .thenReturn(RouteDistributedLock.LockAttempt.error());
        when(trackingLinkMapper.selectByShortCode("LockEr01"))
                .thenReturn(trackingLink(28L, 18L, "wechat", "LockEr01", "https://example.com/error-db", "ACTIVE"));
        when(campaignMapper.selectById(18L))
                .thenReturn(campaign(18L, "ACTIVE", null, null));

        RedirectTarget errorTarget = redirectService.resolve("LockEr01");
        assertThat(errorTarget.targetUrl()).isEqualTo("https://example.com/error-db");

        when(localRouteCache.get("LockBp01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("LockBp01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("LockBp01"))
                .thenReturn(RouteDistributedLock.LockAttempt.bypassed());
        when(trackingLinkMapper.selectByShortCode("LockBp01"))
                .thenReturn(trackingLink(29L, 19L, "douyin", "LockBp01", "https://example.com/bypass-db", "ACTIVE"));
        when(campaignMapper.selectById(19L))
                .thenReturn(campaign(19L, "ACTIVE", null, null));

        RedirectTarget bypassTarget = redirectService.resolve("LockBp01");
        assertThat(bypassTarget.targetUrl()).isEqualTo("https://example.com/bypass-db");

        assertThat(recordedBackoffWaits).isEmpty();
        verify(routeDistributedLock, never()).retryMaxAttempts();
        verify(routeDistributedLock, never()).retryWaitMs();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(routeDistributedLock, never()).recordFallback();
    }

    @Test
    void exitsContentionRetryLoopImmediatelyWhenSubsequentAcquireReturnsError() {
        when(localRouteCache.get("ContEr01")).thenReturn(Optional.empty());
        when(localRouteCache.currentInvalidationGeneration()).thenReturn(50L);
        when(redisRouteCache.get("ContEr01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("ContEr01"))
                .thenReturn(RouteDistributedLock.LockAttempt.contended())
                .thenReturn(RouteDistributedLock.LockAttempt.error());
        when(routeDistributedLock.retryMaxAttempts()).thenReturn(5);
        when(routeDistributedLock.retryWaitMs()).thenReturn(30L);
        when(trackingLinkMapper.selectByShortCode("ContEr01"))
                .thenReturn(trackingLink(32L, 22L, "wechat", "ContEr01", "https://example.com/retry-error-db", "ACTIVE"));
        when(campaignMapper.selectById(22L))
                .thenReturn(campaign(22L, "ACTIVE", null, null));

        RedirectTarget target = redirectService.resolve("ContEr01");

        assertThat(target.targetUrl()).isEqualTo("https://example.com/retry-error-db");
        // 第 1 次重试即遇到 Redis ERROR，必须立刻降级回源，不得空等剩余 4 轮退避
        assertThat(recordedBackoffWaits).containsExactly(30L);
        verify(routeDistributedLock, times(2)).tryAcquire("ContEr01");
        verify(routeDistributedLock, never()).recordFallback();
        verify(routeDistributedLock, never()).release(any(), any());
        verify(trackingLinkMapper, times(1)).selectByShortCode("ContEr01");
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
                trackingLinkService,
                campaignService,
                realLocalCache,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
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
        when(trackingLinkMapper.selectByShortCode("Race0001"))
                .thenReturn(trackingLink(20L, 10L, "douyin", "Race0001", "https://example.com/stale-active", "DISABLED"));
        when(campaignMapper.selectById(10L))
                .thenReturn(campaign(10L, "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)));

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
            assertThat(realLocalCache.get("Race0001")).isEmpty();
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 5. 后续读请求必须 L1 MISS 回源读到最新的 DISABLED 状态，返回 410
            assertThatThrownBy(() -> service.resolve("Race0001"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("TRACKING_LINK_DISABLED"));
            verify(trackingLinkMapper, times(1)).selectByShortCode("Race0001");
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
                trackingLinkService,
                campaignService,
                realLocalCache,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                FIXED_CLOCK
        );

        CountDownLatch dbReadEntered = new CountDownLatch(1);
        CountDownLatch allowDbReadToReturn = new CountDownLatch(1);
        AtomicBoolean firstDbRead = new AtomicBoolean(true);

        when(redisRouteCache.get("BatchR01")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("BatchR01"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-batch-1"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-batch-2"));
        when(trackingLinkMapper.selectByShortCode("BatchR01"))
                .thenReturn(trackingLink(31L, 50L, "wechat", "BatchR01", "https://example.com/campaign-active", "ACTIVE"));
        when(campaignMapper.selectById(50L)).thenAnswer(invocation -> {
            if (firstDbRead.compareAndSet(true, false)) {
                dbReadEntered.countDown();
                assertThat(allowDbReadToReturn.await(5, TimeUnit.SECONDS)).isTrue();
                return campaign(50L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
            }
            return campaign(50L, "PAUSED", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1));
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
            assertThat(realLocalCache.get("BatchR01")).isEmpty();
            assertThat(meterRegistry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

            // 5. 后续读请求必须 L1 MISS 并回源看到最新 PAUSED 活动状态
            assertThatThrownBy(() -> service.resolve("BatchR01"))
                    .isInstanceOf(RedirectUnavailableException.class)
                    .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode())
                            .isEqualTo("CAMPAIGN_PAUSED"));
            verify(campaignMapper, times(2)).selectById(50L);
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
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("Redis write timeout"))
                .when(failingOps).set(any(), any(), any(Duration.class));

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LocalRouteCache realLocalCache = new LocalRouteCache(
                new L1RouteCacheProperties(true, 1000, 30),
                meterRegistry
        );
        RedisRouteCache realRedisCache = new RedisRouteCache(
                failingTemplate,
                JsonMapper.builder().build(),
                new L2RouteCacheProperties(true, "cl:route:", 300, 60),
                meterRegistry
        );
        RouteSingleflight realSingleflight = new RouteSingleflight(
                new SingleflightProperties(true),
                meterRegistry
        );
        RouteDistributedLock realDistributedLock = new RouteDistributedLock(
                failingTemplate,
                new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30),
                meterRegistry
        );
        RedirectService serviceWithRealCaches = new RedirectServiceImpl(
                trackingLinkService,
                campaignService,
                realLocalCache,
                realRedisCache,
                realSingleflight,
                realDistributedLock,
                FIXED_CLOCK,
                recordedBackoffWaits::add
        );

        when(trackingLinkMapper.selectByShortCode("Degr0001"))
                .thenReturn(trackingLink(30L, 40L, "weibo", "Degr0001", "https://example.com/degraded", "ACTIVE"));
        when(campaignMapper.selectById(40L))
                .thenReturn(campaign(40L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)));

        RedirectTarget first = serviceWithRealCaches.resolve("Degr0001");
        RedirectTarget second = serviceWithRealCaches.resolve("Degr0001");

        assertThat(first.targetUrl()).isEqualTo("https://example.com/degraded");
        assertThat(second).isEqualTo(first);
        // 首次 L1 miss -> L2 error -> 分布式锁 error 立即降级（0 退避等待）-> DB 回源并回填 L1；第二次直接命中 L1
        assertThat(recordedBackoffWaits).isEmpty();
        verify(trackingLinkMapper, times(1)).selectByShortCode("Degr0001");
        verify(campaignMapper, times(1)).selectById(40L);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "miss").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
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
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                realLocalCache,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                FIXED_CLOCK
        );

        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch dbLoadEntered = new CountDownLatch(1);
        CountDownLatch releaseDbLoad = new CountDownLatch(1);

        TrackingLinkResponse linkResponse = new TrackingLinkResponse(
                20L, 10L, "douyin", "Hot00001", "https://example.com/hot-campaign", "ACTIVE", FIXED_NOW, FIXED_NOW
        );
        CampaignResponse campaignResponse = new CampaignResponse(
                10L, "热点活动", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1), FIXED_NOW, FIXED_NOW
        );
        RouteSnapshot expectedSnapshot = RouteSnapshot.from(linkResponse, campaignResponse);
        RedirectTarget expectedTarget = new RedirectTarget(
                10L, 20L, "Hot00001", "douyin", "https://example.com/hot-campaign"
        );

        when(redisRouteCache.get("Hot00001")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Hot00001"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-hot-1"));
        when(mockedTrackingLinkService.getByShortCode("Hot00001")).thenAnswer(invocation -> {
            dbLoadEntered.countDown();
            assertThat(releaseDbLoad.await(5, TimeUnit.SECONDS)).isTrue();
            return linkResponse;
        });
        when(mockedCampaignService.getById(10L)).thenReturn(campaignResponse);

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

            verify(mockedTrackingLinkService, times(1)).getByShortCode("Hot00001");
            verify(mockedCampaignService, times(1)).getById(10L);
            verify(redisRouteCache, times(1)).put(expectedSnapshot);
            verify(routeDistributedLock, times(1)).tryAcquire("Hot00001");
            verify(routeDistributedLock, times(1)).release("Hot00001", "tok-hot-1");
            assertThat(meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "leader").counter().count()).isEqualTo(1.0);
            assertThat(meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                    .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter().count()).isEqualTo(31.0);
            assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();

            // 后续请求直接命中 L1，不再进入 Singleflight、分布式锁、Redis 或数据库
            assertThat(service.resolve("Hot00001")).isEqualTo(expectedTarget);
            verify(mockedTrackingLinkService, times(1)).getByShortCode("Hot00001");
            verify(mockedCampaignService, times(1)).getById(10L);
            verify(redisRouteCache, times(1)).put(expectedSnapshot);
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
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                realLocalCache,
                redisRouteCache,
                realSingleflight,
                routeDistributedLock,
                FIXED_CLOCK
        );

        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch dbLoadEntered = new CountDownLatch(1);
        CountDownLatch releaseDbLoad = new CountDownLatch(1);

        when(redisRouteCache.get("Miss4041")).thenReturn(Optional.empty());
        when(routeDistributedLock.tryAcquire("Miss4041"))
                .thenReturn(RouteDistributedLock.LockAttempt.acquired("tok-404-sf"));
        when(mockedTrackingLinkService.getByShortCode("Miss4041")).thenAnswer(invocation -> {
            dbLoadEntered.countDown();
            assertThat(releaseDbLoad.await(5, TimeUnit.SECONDS)).isTrue();
            throw new TrackingLinkNotFoundException("Miss4041");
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

            verify(mockedTrackingLinkService, times(1)).getByShortCode("Miss4041");
            verifyNoInteractions(mockedCampaignService);
            verify(redisRouteCache, never()).put(any());
            verify(routeDistributedLock, times(1)).tryAcquire("Miss4041");
            verify(routeDistributedLock, times(1)).release("Miss4041", "tok-404-sf");
            assertThat(realLocalCache.get("Miss4041")).isEmpty();
            assertThat(meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
        } finally {
            startGate.countDown();
            releaseDbLoad.countDown();
            executor.shutdownNow();
        }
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

    private static TrackingLink trackingLink(
            long id, long campaignId, String channel, String shortCode, String targetUrl, String status
    ) {
        TrackingLink link = new TrackingLink();
        link.setId(id);
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        return link;
    }

    private static Campaign campaign(long id, String status, LocalDateTime startAt, LocalDateTime endAt) {
        Campaign campaign = new Campaign();
        campaign.setId(id);
        campaign.setName("Test Campaign");
        campaign.setStatus(status);
        campaign.setStartAt(startAt);
        campaign.setEndAt(endAt);
        return campaign;
    }
}
