package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.campaign.service.impl.CampaignServiceImpl;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
    private ApplicationEventPublisher eventPublisher;

    private CampaignService campaignService;
    private TrackingLinkService trackingLinkService;
    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        campaignService = new CampaignServiceImpl(campaignMapper, eventPublisher);
        trackingLinkService = new TrackingLinkServiceImpl(
                trackingLinkMapper, campaignService, shortCodeGenerator, transactionManager, eventPublisher
        );
        redirectService = new RedirectServiceImpl(
                trackingLinkService, campaignService, localRouteCache, redisRouteCache, FIXED_CLOCK
        );
    }

    @Test
    void servesActiveRedirectFromL1CacheWithZeroRedisAndZeroServiceCalls() {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService, mockedCampaignService, localRouteCache, redisRouteCache, FIXED_CLOCK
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
        verifyNoInteractions(redisRouteCache, mockedTrackingLinkService, mockedCampaignService);
        verify(localRouteCache, never()).put(any());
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
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService, mockedCampaignService, localRouteCache, redisRouteCache, FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Link01", "wechat", "https://example.com/blocked",
                linkStatus, "ACTIVE", null, null
        );
        when(localRouteCache.get("L1Link01")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> service.resolve("L1Link01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(redisRouteCache, mockedTrackingLinkService, mockedCampaignService);
        verify(localRouteCache, never()).put(any());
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
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService, mockedCampaignService, localRouteCache, redisRouteCache, FIXED_CLOCK
        );
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Camp01", "wechat", "https://example.com/blocked",
                "ACTIVE", campaignStatus, null, null
        );
        when(localRouteCache.get("L1Camp01")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> service.resolve("L1Camp01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(redisRouteCache, mockedTrackingLinkService, mockedCampaignService);
        verify(localRouteCache, never()).put(any());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL1HitWithoutTouchingRedisOrServices() {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        RedirectService service = new RedirectServiceImpl(
                mockedTrackingLinkService, mockedCampaignService, localRouteCache, redisRouteCache, FIXED_CLOCK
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

        verifyNoInteractions(redisRouteCache, mockedTrackingLinkService, mockedCampaignService);
        verify(localRouteCache, never()).put(any());
    }

    @Test
    void servesActiveRedirectFromL2CacheWithZeroDatabaseReadsAndBackfillsL1() {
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
        when(redisRouteCache.get("Hit00001")).thenReturn(Optional.of(cached));

        RedirectTarget target = redirectService.resolve("Hit00001");

        assertThat(target).isEqualTo(new RedirectTarget(
                10L, 20L, "Hit00001", "douyin", "https://example.com/cached-target"
        ));
        verifyNoInteractions(trackingLinkMapper, campaignMapper);
        verify(localRouteCache).put(cached);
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
        when(redisRouteCache.get("HitLink1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitLink1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(trackingLinkMapper, campaignMapper);
        verify(localRouteCache).put(cached);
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
        when(redisRouteCache.get("HitCamp1")).thenReturn(Optional.of(cached));

        assertThatThrownBy(() -> redirectService.resolve("HitCamp1"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo(expectedCode));

        verifyNoInteractions(trackingLinkMapper, campaignMapper);
        verify(localRouteCache).put(cached);
        verify(redisRouteCache, never()).put(any());
    }

    @Test
    void validatesCampaignTimeWindowInMemoryOnL2HitWithoutTouchingDatabase() {
        RouteSnapshot notStarted = new RouteSnapshot(
                10L, 20L, "HitFut01", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1)
        );
        when(localRouteCache.get("HitFut01")).thenReturn(Optional.empty());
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

        verifyNoInteractions(trackingLinkMapper, campaignMapper);
        verify(localRouteCache).put(notStarted);
        verify(localRouteCache).put(expired);
        verify(redisRouteCache, never()).put(any());
    }

    @Test
    void queriesDatabaseAndPopulatesBothL2AndL1CachesOnDoubleMiss() {
        when(localRouteCache.get("Miss0001")).thenReturn(Optional.empty());
        when(redisRouteCache.get("Miss0001")).thenReturn(Optional.empty());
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
        InOrder order = inOrder(redisRouteCache, localRouteCache);
        order.verify(redisRouteCache).put(l2Captor.capture());
        order.verify(localRouteCache).put(l1Captor.capture());
        assertThat(l2Captor.getValue()).isEqualTo(expectedSnapshot);
        assertThat(l1Captor.getValue()).isEqualTo(expectedSnapshot);
    }

    @Test
    void populatesBothL2AndL1CachesOnMissBeforeRunningSharedValidationForInactiveLink() {
        when(localRouteCache.get("MissPau1")).thenReturn(Optional.empty());
        when(redisRouteCache.get("MissPau1")).thenReturn(Optional.empty());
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
        verify(localRouteCache).put(expected);
    }

    @Test
    void doesNotPopulateL1OrL2CacheWhenShortCodeOrCampaignDoesNotExist() {
        when(localRouteCache.get("NoSuch01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("NoSuch01")).thenReturn(Optional.empty());
        when(trackingLinkMapper.selectByShortCode("NoSuch01")).thenReturn(null);

        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verifyNoInteractions(campaignMapper);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).put(any());

        when(localRouteCache.get("AbCd1234")).thenReturn(Optional.empty());
        when(redisRouteCache.get("AbCd1234")).thenReturn(Optional.empty());
        when(trackingLinkMapper.selectByShortCode("AbCd1234"))
                .thenReturn(trackingLink(22L, 12L, "wechat", "abcd1234", "https://example.com/lower", "ACTIVE"));

        assertThatThrownBy(() -> redirectService.resolve("AbCd1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verifyNoInteractions(campaignMapper);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).put(any());

        when(localRouteCache.get("Orphan01")).thenReturn(Optional.empty());
        when(redisRouteCache.get("Orphan01")).thenReturn(Optional.empty());
        when(trackingLinkMapper.selectByShortCode("Orphan01"))
                .thenReturn(trackingLink(23L, 999L, "wechat", "Orphan01", "https://example.com/orphan", "ACTIVE"));
        when(campaignMapper.selectById(999L)).thenReturn(null);

        assertThatThrownBy(() -> redirectService.resolve("Orphan01"))
                .isInstanceOf(CampaignNotFoundException.class);
        verify(redisRouteCache, never()).put(any());
        verify(localRouteCache, never()).put(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToDatabaseWhenRedisOutageOccursAndServesSubsequentReadFromL1() {
        StringRedisTemplate failingTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> failingOps = mock(ValueOperations.class);
        when(failingTemplate.opsForValue()).thenReturn(failingOps);
        when(failingOps.get("cl:route:Degr0001"))
                .thenThrow(new RedisConnectionFailureException("Redis read timeout"));
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("Redis write timeout"))
                .when(failingOps).set(any(), any(), any(java.time.Duration.class));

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
        RedirectService serviceWithRealCaches = new RedirectServiceImpl(
                trackingLinkService, campaignService, realLocalCache, realRedisCache, FIXED_CLOCK
        );

        when(trackingLinkMapper.selectByShortCode("Degr0001"))
                .thenReturn(trackingLink(30L, 40L, "weibo", "Degr0001", "https://example.com/degraded", "ACTIVE"));
        when(campaignMapper.selectById(40L))
                .thenReturn(campaign(40L, "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.plusDays(1)));

        RedirectTarget first = serviceWithRealCaches.resolve("Degr0001");
        RedirectTarget second = serviceWithRealCaches.resolve("Degr0001");

        assertThat(first.targetUrl()).isEqualTo("https://example.com/degraded");
        assertThat(second).isEqualTo(first);
        // 首次 L1 miss -> L2 error -> DB 回源并回填 L1；第二次直接命中 L1，不再触碰 Redis 与 DB
        verify(trackingLinkMapper, times(1)).selectByShortCode("Degr0001");
        verify(campaignMapper, times(1)).selectById(40L);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "miss").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(LocalRouteCache.REQUESTS_METRIC)
                .tag(LocalRouteCache.RESULT_TAG, "hit").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, "error").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RedisRouteCache.WRITE_FAILED_METRIC).counter().count()).isEqualTo(1.0);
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
