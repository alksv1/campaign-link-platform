package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.HeavyKeeperHotkeyDetector;
import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.risk.config.RiskControlProperties;
import com.alksv1.campaignlink.risk.exception.CampaignBlockedException;
import com.alksv1.campaignlink.risk.model.BanState;
import com.alksv1.campaignlink.risk.service.CampaignBanRegistry;
import com.alksv1.campaignlink.risk.service.impl.DefaultCampaignBanRegistry;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedirectHotkeySamplingTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Test
    void doesNotRecordHotkeyAccessOn404BloomMissOrDbMiss() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteSnapshotMapper mapper = mock(RouteSnapshotMapper.class);
        LocalRouteCache l1 = mock(LocalRouteCache.class);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteDistributedLock lock = mock(RouteDistributedLock.class);
        HotkeyDetector detector = mock(HotkeyDetector.class);
        HotkeyPromotionManager promotionManager = mock(HotkeyPromotionManager.class);
        CampaignBanRegistry banRegistry = mock(CampaignBanRegistry.class);

        when(l1.lookup(anyString())).thenReturn(LocalRouteCache.LookupResult.miss());
        when(banRegistry.findBlockedStateByShortCode(anyString())).thenReturn(Optional.empty());
        when(bloom.mightContain("MissBl01")).thenReturn(false);
        when(bloom.mightContain("MissDb01")).thenReturn(true);
        when(l2.isEnabled()).thenReturn(false);
        when(l2.get("MissDb01")).thenReturn(Optional.empty());
        when(mapper.selectByShortCode("MissDb01")).thenReturn(null);

        RedirectService service = buildService(
                mapper, l1, bloom, l2, lock, detector, promotionManager, banRegistry, HotkeyProperties.defaults(), registry
        );

        assertThatThrownBy(() -> service.resolve("MissBl01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        assertThatThrownBy(() -> service.resolve("MissDb01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);

        verify(detector, never()).recordAccess(any());
    }

    @Test
    void doesNotRecordHotkeyAccessOn410DisabledExpiredNotStartedOrBlocked() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteSnapshotMapper mapper = mock(RouteSnapshotMapper.class);
        LocalRouteCache l1 = mock(LocalRouteCache.class);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteDistributedLock lock = mock(RouteDistributedLock.class);
        HotkeyDetector detector = mock(HotkeyDetector.class);
        HotkeyPromotionManager promotionManager = mock(HotkeyPromotionManager.class);
        CampaignBanRegistry banRegistry = mock(CampaignBanRegistry.class);

        RouteSnapshot disabledSnapshot = new RouteSnapshot(
                10L, 101L, "Disab001", "wechat", "https://example.com/disabled",
                "DISABLED", "ACTIVE", null, null, 0L
        );
        RouteSnapshot expiredSnapshot = new RouteSnapshot(
                11L, 102L, "Expir001", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(2), FIXED_NOW.minusSeconds(1), 0L
        );
        RouteSnapshot notStartedSnapshot = new RouteSnapshot(
                12L, 103L, "Futur001", "wechat", "https://example.com/future",
                "ACTIVE", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1), 0L
        );
        RouteSnapshot blockedL1Snapshot = new RouteSnapshot(
                13L, 104L, "BlkL1001", "wechat", "https://example.com/blocked-l1",
                "ACTIVE", "BLOCKED", null, null, 1L
        );

        when(l1.lookup("Disab001")).thenReturn(LocalRouteCache.LookupResult.freshHit(disabledSnapshot));
        when(l1.lookup("Expir001")).thenReturn(LocalRouteCache.LookupResult.freshHit(expiredSnapshot));
        when(l1.lookup("Futur001")).thenReturn(LocalRouteCache.LookupResult.freshHit(notStartedSnapshot));
        when(l1.lookup("BlkL1001")).thenReturn(LocalRouteCache.LookupResult.freshHit(blockedL1Snapshot));
        when(l1.lookup("BlkMs001")).thenReturn(LocalRouteCache.LookupResult.miss());

        when(banRegistry.isBlocked(10L, "ACTIVE", 0L)).thenReturn(false);
        when(banRegistry.isBlocked(11L, "ACTIVE", 0L)).thenReturn(false);
        when(banRegistry.isBlocked(12L, "ACTIVE", 0L)).thenReturn(false);
        when(banRegistry.isBlocked(13L, "BLOCKED", 1L)).thenReturn(true);
        when(banRegistry.localState(13L)).thenReturn(Optional.of(
                new BanState(13L, true, 1L, "risk-ban", Instant.now(FIXED_CLOCK))
        ));
        when(banRegistry.findBlockedStateByShortCode("BlkMs001")).thenReturn(Optional.of(
                new BanState(14L, true, 2L, "fast-path-ban", Instant.now(FIXED_CLOCK))
        ));

        RedirectService service = buildService(
                mapper, l1, bloom, l2, lock, detector, promotionManager, banRegistry, HotkeyProperties.defaults(), registry
        );

        assertThatThrownBy(() -> service.resolve("Disab001"))
                .isInstanceOf(RedirectUnavailableException.class);
        assertThatThrownBy(() -> service.resolve("Expir001"))
                .isInstanceOf(RedirectUnavailableException.class);
        assertThatThrownBy(() -> service.resolve("Futur001"))
                .isInstanceOf(RedirectUnavailableException.class);
        assertThatThrownBy(() -> service.resolve("BlkL1001"))
                .isInstanceOf(CampaignBlockedException.class);
        assertThatThrownBy(() -> service.resolve("BlkMs001"))
                .isInstanceOf(CampaignBlockedException.class);

        verify(detector, never()).recordAccess(any());
        verify(l1).evict("BlkL1001");
        verify(promotionManager).suppressAll(List.of("BlkL1001"));
    }

    @Test
    void repeated404And410RequestsCannotPolluteHeavyKeeperOrHotL1WhileValid302PromotesNormally() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                registry,
                tickerNanos::get,
                max -> 0L
        );
        HotkeyProperties hotkeyProps = new HotkeyProperties(
                true, 4, 256, 10, 1.08, Duration.ofSeconds(60), 4096, 1, Duration.ofSeconds(2),
                true, 200L, 100L, Duration.ofSeconds(15), Duration.ofSeconds(10), 120L
        );
        DefaultHotkeyPromotionManager promotionManager = new DefaultHotkeyPromotionManager(
                hotkeyProps, registry, FIXED_CLOCK
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                registry
        );
        DefaultCampaignBanRegistry banRegistry = new DefaultCampaignBanRegistry(
                mock(StringRedisTemplate.class),
                JsonMapper.builder().build(),
                breaker,
                RiskControlProperties.defaults(),
                registry,
                FIXED_CLOCK
        );

        RouteSnapshotMapper mapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteDistributedLock lock = mock(RouteDistributedLock.class);

        RouteSnapshot validSnapshot = new RouteSnapshot(
                20L, 201L, "Valid001", "douyin", "https://example.com/valid-302",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1), 0L
        );
        RouteSnapshot disabledSnapshot = new RouteSnapshot(
                21L, 202L, "Disab001", "wechat", "https://example.com/disabled",
                "DISABLED", "ACTIVE", null, null, 0L
        );
        RouteSnapshot expiredSnapshot = new RouteSnapshot(
                22L, 203L, "Expir001", "wechat", "https://example.com/expired",
                "ACTIVE", "ACTIVE", FIXED_NOW.minusDays(2), FIXED_NOW.minusMinutes(1), 0L
        );
        RouteSnapshot blockedSnapshot = new RouteSnapshot(
                23L, 204L, "Block001", "weibo", "https://example.com/blocked",
                "ACTIVE", "BLOCKED", null, null, 1L
        );

        when(bloom.mightContain("AtkBlm01")).thenReturn(false);
        when(bloom.mightContain("AtkDb001")).thenReturn(true);
        when(bloom.mightContain("Disab001")).thenReturn(true);
        when(bloom.mightContain("Expir001")).thenReturn(true);
        when(bloom.mightContain("Block001")).thenReturn(true);
        when(bloom.mightContain("Valid001")).thenReturn(true);

        when(l2.isEnabled()).thenReturn(false);
        when(l2.get(anyString())).thenReturn(Optional.empty());

        when(mapper.selectByShortCode("AtkDb001")).thenReturn(null);
        when(mapper.selectByShortCode("Disab001")).thenReturn(disabledSnapshot);
        when(mapper.selectByShortCode("Expir001")).thenReturn(expiredSnapshot);
        when(mapper.selectByShortCode("Block001")).thenReturn(blockedSnapshot);
        when(mapper.selectByShortCode("Valid001")).thenReturn(validSnapshot);

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(
                hotkeyProps, promotionManager, registry, FIXED_CLOCK
        )) {
            detector.start();

            RedirectService service = buildService(
                    mapper, realL1, bloom, l2, lock, detector, promotionManager, banRegistry, hotkeyProps, registry
            );

            for (int i = 0; i < 300; i++) {
                assertThatThrownBy(() -> service.resolve("AtkBlm01"))
                        .isInstanceOf(TrackingLinkNotFoundException.class);
                assertThatThrownBy(() -> service.resolve("AtkDb001"))
                        .isInstanceOf(TrackingLinkNotFoundException.class);
                assertThatThrownBy(() -> service.resolve("Disab001"))
                        .isInstanceOf(RedirectUnavailableException.class);
                assertThatThrownBy(() -> service.resolve("Expir001"))
                        .isInstanceOf(RedirectUnavailableException.class);
                assertThatThrownBy(() -> service.resolve("Block001"))
                        .isInstanceOf(CampaignBlockedException.class);
            }
            detector.flushNow();

            assertThat(detector.topK()).isEmpty();
            assertThat(detector.estimateCount("AtkBlm01")).isZero();
            assertThat(detector.estimateCount("AtkDb001")).isZero();
            assertThat(detector.estimateCount("Disab001")).isZero();
            assertThat(detector.estimateCount("Expir001")).isZero();
            assertThat(detector.estimateCount("Block001")).isZero();
            assertThat(promotionManager.activeHotCount()).isZero();
            assertThat(promotionManager.isHot("AtkBlm01")).isFalse();
            assertThat(promotionManager.isHot("AtkDb001")).isFalse();
            assertThat(promotionManager.isHot("Disab001")).isFalse();
            assertThat(promotionManager.isHot("Expir001")).isFalse();
            assertThat(promotionManager.isHot("Block001")).isFalse();

            // Valid 302 requests (MISS -> L1 FRESH_HIT -> STALE_HIT) record access and promote normally
            for (int i = 0; i < 200; i++) {
                assertThat(service.resolve("Valid001").targetUrl()).isEqualTo("https://example.com/valid-302");
            }
            tickerNanos.addAndGet(Duration.ofSeconds(40).toNanos());
            for (int i = 0; i < 50; i++) {
                assertThat(service.resolve("Valid001").targetUrl()).isEqualTo("https://example.com/valid-302");
            }
            detector.flushNow();

            assertThat(detector.topK()).containsExactly(new HotkeyEntry("Valid001", 250L));
            assertThat(promotionManager.isHot("Valid001")).isTrue();
            assertThat(promotionManager.activeHotCount()).isEqualTo(1);
        }
    }

    @Test
    void suppressesBlockedShortCodeAndEvictsL1WhenDiscoveredViaSqlPath() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteSnapshotMapper mapper = mock(RouteSnapshotMapper.class);
        LocalRouteCache mockedL1 = mock(LocalRouteCache.class);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteDistributedLock lock = mock(RouteDistributedLock.class);
        HotkeyDetector detector = mock(HotkeyDetector.class);
        HotkeyPromotionManager mockedPromotion = mock(HotkeyPromotionManager.class);
        CampaignBanRegistry banRegistry = new DefaultCampaignBanRegistry(
                mock(StringRedisTemplate.class),
                JsonMapper.builder().build(),
                new RedisCircuitBreaker(
                        new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                        registry
                ),
                RiskControlProperties.defaults(),
                registry,
                FIXED_CLOCK
        );

        RouteSnapshot sqlBlocked = new RouteSnapshot(
                30L, 301L, "SqlBan01", "douyin", "https://example.com/sql-blocked",
                "ACTIVE", "BLOCKED", null, null, 1L
        );
        when(mockedL1.lookup("SqlBan01")).thenReturn(LocalRouteCache.LookupResult.miss());
        when(bloom.mightContain("SqlBan01")).thenReturn(true);
        when(l2.isEnabled()).thenReturn(false);
        when(l2.get("SqlBan01")).thenReturn(Optional.empty());
        when(mapper.selectByShortCode("SqlBan01")).thenReturn(sqlBlocked);

        RedirectService serviceWithMockPromotion = buildService(
                mapper, mockedL1, bloom, l2, lock, detector, mockedPromotion, banRegistry, HotkeyProperties.defaults(), registry
        );

        assertThatThrownBy(() -> serviceWithMockPromotion.resolve("SqlBan01"))
                .isInstanceOf(CampaignBlockedException.class);

        verify(mockedL1).evict("SqlBan01");
        verify(mockedPromotion).suppressAll(List.of("SqlBan01"));
        verify(mockedPromotion, never()).evictAll(any());
        verify(detector, never()).recordAccess(any());

        // Verify with real DefaultHotkeyPromotionManager that subsequent reconcile cannot re-promote SqlBan02
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry
        );
        DefaultHotkeyPromotionManager realPromotion = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), isolatedRegistry, FIXED_CLOCK
        );
        realPromotion.reconcile(List.of(new HotkeyEntry("SqlBan02", 500L)));
        assertThat(realPromotion.isHot("SqlBan02")).isTrue();

        RouteSnapshot sqlBlocked2 = new RouteSnapshot(
                31L, 302L, "SqlBan02", "douyin", "https://example.com/sql-blocked-2",
                "ACTIVE", "BLOCKED", null, null, 1L
        );
        when(bloom.mightContain("SqlBan02")).thenReturn(true);
        when(l2.get("SqlBan02")).thenReturn(Optional.empty());
        when(mapper.selectByShortCode("SqlBan02")).thenReturn(sqlBlocked2);

        DefaultCampaignBanRegistry isolatedBanRegistry = new DefaultCampaignBanRegistry(
                mock(StringRedisTemplate.class),
                JsonMapper.builder().build(),
                new RedisCircuitBreaker(
                        new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                        isolatedRegistry
                ),
                RiskControlProperties.defaults(),
                isolatedRegistry,
                FIXED_CLOCK
        );
        RedirectService serviceWithRealPromotion = buildService(
                mapper, realL1, bloom, l2, lock, detector, realPromotion, isolatedBanRegistry, HotkeyProperties.defaults(), isolatedRegistry
        );

        assertThatThrownBy(() -> serviceWithRealPromotion.resolve("SqlBan02"))
                .isInstanceOf(CampaignBlockedException.class);

        assertThat(realL1.lookup("SqlBan02").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(realPromotion.isHot("SqlBan02")).isFalse();
        realPromotion.reconcile(List.of(new HotkeyEntry("SqlBan02", 10_000L)));
        assertThat(realPromotion.isHot("SqlBan02")).isFalse();
    }

    @Test
    void suppressesBlockedShortCodeAndEvictsL1WhenDiscoveredViaL2Path() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteSnapshotMapper mapper = mock(RouteSnapshotMapper.class);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                registry
        );
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteDistributedLock lock = mock(RouteDistributedLock.class);
        HotkeyDetector detector = mock(HotkeyDetector.class);
        DefaultHotkeyPromotionManager realPromotion = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), registry, FIXED_CLOCK
        );
        DefaultCampaignBanRegistry banRegistry = new DefaultCampaignBanRegistry(
                mock(StringRedisTemplate.class),
                JsonMapper.builder().build(),
                new RedisCircuitBreaker(
                        new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                        registry
                ),
                RiskControlProperties.defaults(),
                registry,
                FIXED_CLOCK
        );

        // Pre-promote L2Ban001 to HOT_L1 before remote block is learned via L2 cache hit
        realPromotion.reconcile(List.of(new HotkeyEntry("L2Ban001", 500L)));
        assertThat(realPromotion.isHot("L2Ban001")).isTrue();

        RouteSnapshot l2Blocked = new RouteSnapshot(
                40L, 401L, "L2Ban001", "wechat", "https://example.com/l2-blocked",
                "ACTIVE", "BLOCKED", null, null, 1L
        );
        when(bloom.mightContain("L2Ban001")).thenReturn(true);
        when(l2.isEnabled()).thenReturn(true);
        when(l2.get("L2Ban001")).thenReturn(Optional.of(l2Blocked));

        RedirectService service = buildService(
                mapper, realL1, bloom, l2, lock, detector, realPromotion, banRegistry, HotkeyProperties.defaults(), registry
        );

        assertThatThrownBy(() -> service.resolve("L2Ban001"))
                .isInstanceOf(CampaignBlockedException.class);

        assertThat(realL1.lookup("L2Ban001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(realPromotion.isHot("L2Ban001")).isFalse();
        realPromotion.reconcile(List.of(new HotkeyEntry("L2Ban001", 10_000L)));
        assertThat(realPromotion.isHot("L2Ban001")).isFalse();
        verify(detector, never()).recordAccess(any());
        verify(mapper, never()).selectByShortCode(anyString());
    }

    private RedirectService buildService(
            RouteSnapshotMapper mapper,
            LocalRouteCache l1,
            RouteBloomFilter bloom,
            RedisRouteCache l2,
            RouteDistributedLock lock,
            HotkeyDetector detector,
            HotkeyPromotionManager promotionManager,
            CampaignBanRegistry banRegistry,
            HotkeyProperties hotkeyProperties,
            SimpleMeterRegistry registry
    ) {
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                registry
        );
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), registry);
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1),
                registry
        );
        return new RedirectServiceImpl(
                mapper,
                l1,
                bloom,
                l2,
                singleflight,
                lock,
                limiter,
                breaker,
                Runnable::run,
                detector,
                promotionManager,
                hotkeyProperties,
                banRegistry,
                registry,
                FIXED_CLOCK,
                ms -> { }
        );
    }
}
