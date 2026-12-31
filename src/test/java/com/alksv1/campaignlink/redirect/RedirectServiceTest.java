package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_service;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=false",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.cache.lock.enabled=false"
})
@Transactional
class RedirectServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private RouteSnapshotMapper routeSnapshotMapper;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private RouteBloomFilter routeBloomFilter;

    @Autowired
    private RedisRouteCache redisRouteCache;

    @Autowired
    private RouteSingleflight routeSingleflight;

    @Autowired
    private RouteDistributedLock routeDistributedLock;

    @Autowired
    private RouteDbBacksourceLimiter routeDbBacksourceLimiter;

    @Autowired
    private RedisCircuitBreaker redisCircuitBreaker;

    @Autowired
    @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN)
    private Executor l1RefreshExecutor;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private RedirectService springRedirectService;

    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        redirectService = new RedirectServiceImpl(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                meterRegistry,
                FIXED_CLOCK
        );
    }

    @Test
    void resolvesActiveLinkWithinCampaignTimeWindowIncludingBoundaries() {
        long campaignId = insertCampaign("有效期内活动", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1));
        long linkId = insertTrackingLink(campaignId, "wechat", "ActWin01", "https://example.com/in-window", "ACTIVE");

        RedirectTarget target = redirectService.resolve("ActWin01");
        assertThat(target.campaignId()).isEqualTo(campaignId);
        assertThat(target.trackingLinkId()).isEqualTo(linkId);
        assertThat(target.shortCode()).isEqualTo("ActWin01");
        assertThat(target.channel()).isEqualTo("wechat");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/in-window");

        long startBoundaryCampaign = insertCampaign("开始边界活动", "ACTIVE", FIXED_NOW, FIXED_NOW.plusDays(1));
        insertTrackingLink(startBoundaryCampaign, "douyin", "StartB01", "https://example.com/start-boundary", "ACTIVE");
        assertThat(redirectService.resolve("StartB01").targetUrl()).isEqualTo("https://example.com/start-boundary");

        long endBoundaryCampaign = insertCampaign("结束边界活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW);
        insertTrackingLink(endBoundaryCampaign, "weibo", "EndBnd01", "https://example.com/end-boundary", "ACTIVE");
        assertThat(redirectService.resolve("EndBnd01").targetUrl()).isEqualTo("https://example.com/end-boundary");
    }

    @Test
    void resolvesActiveLinkWhenCampaignHasNoTimeWindowLimits() {
        long campaignId = insertCampaign("无限期活动", "ACTIVE", null, null);
        long linkId = insertTrackingLink(campaignId, "email", "NoLim001", "https://example.com/no-limit", "ACTIVE");

        RedirectTarget target = springRedirectService.resolve("NoLim001");
        assertThat(target.campaignId()).isEqualTo(campaignId);
        assertThat(target.trackingLinkId()).isEqualTo(linkId);
        assertThat(target.shortCode()).isEqualTo("NoLim001");
        assertThat(target.channel()).isEqualTo("email");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/no-limit");
    }

    @Test
    void resolvesShortCodeCaseSensitivelyAndThrowsWhenMissing() {
        long campaignId = insertCampaign("大小写敏感活动", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "AbCd1234", "https://example.com/upper", "ACTIVE");
        insertTrackingLink(campaignId, "douyin", "abcd1234", "https://example.com/lower", "ACTIVE");

        assertThat(redirectService.resolve("AbCd1234").targetUrl()).isEqualTo("https://example.com/upper");
        assertThat(redirectService.resolve("abcd1234").targetUrl()).isEqualTo("https://example.com/lower");

        assertThatThrownBy(() -> redirectService.resolve("ABCD1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
    }

    @Test
    void throwsTrackingLinkNotFoundWhenSnapshotIsNullOrShortCodeDoesNotStrictlyMatch() {
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        when(mockedMapper.selectByShortCode("Absent01")).thenReturn(null);
        when(mockedMapper.selectByShortCode("AbCd1234")).thenReturn(new RouteSnapshot(
                10L, 20L, "abcd1234", "wechat", "https://example.com/lower", "ACTIVE", "ACTIVE", null, null
        ));
        when(mockedMapper.selectByShortCode("Trim0001 ")).thenReturn(new RouteSnapshot(
                10L, 21L, "Trim0001", "wechat", "https://example.com/trimmed", "ACTIVE", "ACTIVE", null, null
        ));

        RedirectService isolatedService = new RedirectServiceImpl(
                mockedMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                meterRegistry,
                FIXED_CLOCK
        );

        assertThatThrownBy(() -> isolatedService.resolve("Absent01"))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("Absent01");
        assertThatThrownBy(() -> isolatedService.resolve("AbCd1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("AbCd1234");
        assertThatThrownBy(() -> isolatedService.resolve("Trim0001 "))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("Trim0001 ");
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void throwsRedirectUnavailableWhenTrackingLinkIsNotActive(String linkStatus, String expectedCode) {
        long campaignId = insertCampaign("活动正常", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "LinkSt01", "https://example.com/blocked", linkStatus);

        assertThatThrownBy(() -> redirectService.resolve("LinkSt01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo(expectedCode);
                    assertThat(unavailable.getMessage()).contains(linkStatus);
                });
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, CAMPAIGN_NOT_ACTIVE",
            "PAUSED, CAMPAIGN_PAUSED",
            "ENDED, CAMPAIGN_ENDED",
            "BANNED, CAMPAIGN_BANNED"
    })
    void throwsRedirectUnavailableWhenCampaignIsNotActive(String campaignStatus, String expectedCode) {
        long campaignId = insertCampaign("活动不可用", campaignStatus, null, null);
        insertTrackingLink(campaignId, "wechat", "CampSt01", "https://example.com/blocked", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("CampSt01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo(expectedCode);
                    assertThat(unavailable.getMessage()).contains(campaignStatus);
                });
    }

    @Test
    void throwsRedirectUnavailableWhenCampaignHasNotStartedOrHasExpired() {
        long futureCampaign = insertCampaign("未开始活动", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(futureCampaign, "wechat", "Future01", "https://example.com/future", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("Future01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo("CAMPAIGN_NOT_STARTED");
                });

        long expiredCampaign = insertCampaign("已过期活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1));
        insertTrackingLink(expiredCampaign, "wechat", "Expire01", "https://example.com/expired", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("Expire01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo("CAMPAIGN_EXPIRED");
                });
    }

    @Test
    void recordsHotkeyAccessAfterValidationOnValidFreshHitAndSkipsBlankShortCode() {
        LocalRouteCache mockedL1 = mock(LocalRouteCache.class);
        HotkeyDetector mockedDetector = mock(HotkeyDetector.class);
        HotkeyPromotionManager mockedPromotion = mock(HotkeyPromotionManager.class);
        RouteSnapshot cached = new RouteSnapshot(
                10L, 20L, "L1Hot001", "wechat", "https://example.com/hot-l1",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        when(mockedL1.lookup("L1Hot001")).thenReturn(LocalRouteCache.LookupResult.freshHit(cached));
        when(mockedL1.lookup("   ")).thenReturn(LocalRouteCache.LookupResult.miss());

        RedirectService service = new RedirectServiceImpl(
                routeSnapshotMapper,
                mockedL1,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                Runnable::run,
                mockedDetector,
                mockedPromotion,
                HotkeyProperties.defaults(),
                new SimpleMeterRegistry(),
                FIXED_CLOCK
        );

        assertThat(service.resolve("L1Hot001").targetUrl()).isEqualTo("https://example.com/hot-l1");
        InOrder order = inOrder(mockedL1, mockedDetector);
        order.verify(mockedL1).lookup("L1Hot001");
        order.verify(mockedDetector).recordAccess("L1Hot001");

        assertThatThrownBy(() -> service.resolve("   "))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        verify(mockedDetector, never()).recordAccess("   ");
    }

    @Test
    void appliesExtendedL1LogicalTtlAndIncrementsMetricForPromotedHotKeyOnMissAndStaleRefresh() {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        AtomicLong tickerNanos = new AtomicLong(0L);
        L1RouteCacheProperties l1Props = new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256);
        LocalRouteCache realL1 = new LocalRouteCache(l1Props, isolatedRegistry, tickerNanos::get, max -> 0L);

        HotkeyProperties hotkeyProps = new HotkeyProperties(
                true, 4, 256, 20, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2),
                true, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager promotionManager = new DefaultHotkeyPromotionManager(
                hotkeyProps, isolatedRegistry, FIXED_CLOCK
        );
        HotkeyDetector mockedDetector = mock(HotkeyDetector.class);

        RouteSnapshot snapshot = new RouteSnapshot(
                10L, 20L, "Promo001", "douyin", "https://example.com/promo-hot",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1)
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        when(mockedMapper.selectByShortCode("Promo001")).thenReturn(snapshot);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        when(mockedL2.isEnabled()).thenReturn(true);
        when(mockedL2.get("Promo001")).thenReturn(Optional.of(snapshot));

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realL1,
                routeBloomFilter,
                mockedL2,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                Runnable::run,
                mockedDetector,
                promotionManager,
                hotkeyProps,
                isolatedRegistry,
                FIXED_CLOCK
        );

        // 将 Promo001 晋升至 HOT_L1
        promotionManager.reconcile(List.of(new HotkeyEntry("Promo001", 250L)));
        assertThat(promotionManager.isHot("Promo001")).isTrue();

        // 1. 首次 MISS 回填 L1：获得 120s 延长逻辑 TTL 且 l1.promotions 计数 +1
        assertThat(service.resolve("Promo001").targetUrl()).isEqualTo("https://example.com/promo-hot");
        assertThat(isolatedRegistry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC).counter().count())
                .isEqualTo(1.0);

        // 60s（超过常规 30s）仍为 FRESH_HIT，不触发回源也不重复自增 l1.promotions
        tickerNanos.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(realL1.lookup("Promo001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // 120s 到达逻辑过期边界：resolve 命中 STALE_HIT 并触发同步执行器后台刷新，再次以 120s 延长 TTL 写回，l1.promotions +1 (=2)
        tickerNanos.addAndGet(Duration.ofSeconds(60).toNanos());
        assertThat(service.resolve("Promo001").targetUrl()).isEqualTo("https://example.com/promo-hot");
        assertThat(isolatedRegistry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC).counter().count())
                .isEqualTo(2.0);

        // 刷新后推进 90s 仍为 FRESH_HIT，证明异步刷新也应用了 120s 延长逻辑 TTL
        tickerNanos.addAndGet(Duration.ofSeconds(90).toNanos());
        assertThat(realL1.lookup("Promo001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // 2. 若写失效导致 putIfUnchanged 返回 false，不得误记 l1.promotions
        LocalRouteCache rejectingL1 = mock(LocalRouteCache.class);
        when(rejectingL1.lookup("Promo001")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(rejectingL1.currentInvalidationGeneration()).thenReturn(1L);
        when(rejectingL1.putIfUnchanged(any(), anyLong(), any())).thenReturn(false);

        RedirectService rejectingService = new RedirectServiceImpl(
                mockedMapper,
                rejectingL1,
                routeBloomFilter,
                mockedL2,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                Runnable::run,
                mockedDetector,
                promotionManager,
                hotkeyProps,
                isolatedRegistry,
                FIXED_CLOCK
        );
        rejectingService.resolve("Promo001");
        assertThat(isolatedRegistry.get(DefaultHotkeyPromotionManager.L1_PROMOTIONS_METRIC).counter().count())
                .isEqualTo(2.0);
    }

    private long insertCampaign(String name, String status, LocalDateTime startAt, LocalDateTime endAt) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaign.setStartAt(startAt);
        campaign.setEndAt(endAt);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
        return link.getId();
    }
}
