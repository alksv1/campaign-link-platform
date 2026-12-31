package com.alksv1.campaignlink.risk;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.service.impl.DefaultHotkeyPromotionManager;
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
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.risk.config.RiskControlProperties;
import com.alksv1.campaignlink.risk.exception.CampaignBlockedException;
import com.alksv1.campaignlink.risk.model.BanState;
import com.alksv1.campaignlink.risk.service.CampaignBanRegistry;
import com.alksv1.campaignlink.risk.service.impl.DefaultCampaignBanRegistry;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_risk_e2e;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=true",
        "campaign-link.cache.l1.logical-expire-enabled=true",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.cache.lock.enabled=false",
        "campaign-link.risk.ban-sync-on-startup=false"
})
@AutoConfigureMockMvc
class RedirectRiskControlEndToEndTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private CampaignService campaignService;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private HotkeyPromotionManager hotkeyPromotionManager;

    @Autowired
    private CampaignBanRegistry campaignBanRegistry;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RedisRouteCache redisRouteCache;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM click_event");
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    /**
     * Critical Invariant 1 & 4:
     * Promote short code to HOT_L1 (120s extended logical TTL) -> verify 302 L1 FRESH_HIT ->
     * POST /api/campaigns/{id}/block -> immediate 410 Gone (CAMPAIGN_BLOCKED) with Cache-Control: no-store,
     * L1 hard-evicted, hotkeyPromotionManager.isHot == false (and stays false across reconcile!),
     * then POST /api/campaigns/{id}/unblock (targetStatus=ACTIVE) -> immediate 302 recovery.
     */
    @Test
    void blockingPromotedHotL1CampaignPurgesCachesAndHotkeysImmediatelyAndRecoversOnUnblock() throws Exception {
        long campaignId = insertCampaign("爆款热链活动", "ACTIVE");
        String shortCode = "HotBan01";
        insertTrackingLink(campaignId, "douyin", shortCode, "https://example.com/hot-landing", "ACTIVE");

        // Promote short code into HOT_L1
        hotkeyPromotionManager.reconcile(List.of(new HotkeyEntry(shortCode, 500L)));
        assertThat(hotkeyPromotionManager.isHot(shortCode)).isTrue();

        // Warm L1 with extended HOT_L1 logical TTL & verify 302
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/hot-landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // Execute emergency block via HTTP API
        mvc.perform(post("/api/campaigns/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"e2e-hot-takedown"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BLOCKED"))
                .andExpect(jsonPath("$.banVersion").value(1));

        // Immediately verify L1 hard-evicted, L2 evictAll invoked, and HOT_L1 demoted
        assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(hotkeyPromotionManager.isHot(shortCode)).isFalse();
        verify(redisRouteCache).evictAll(List.of(shortCode));

        // Residual HeavyKeeper count must NOT re-promote banned short code while blocked
        hotkeyPromotionManager.reconcile(List.of(new HotkeyEntry(shortCode, 10_000L)));
        assertThat(hotkeyPromotionManager.isHot(shortCode)).isFalse();

        // Immediately verify GET /r/{shortCode} returns 410 Gone (CAMPAIGN_BLOCKED) with no-store & no Location
        double blockedBefore = meterRegistry.get(DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC).counter().count();
        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isGone())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        assertThat(meterRegistry.get(DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC).counter().count())
                .isEqualTo(blockedBefore + 1.0);

        // Unblock back to ACTIVE (banVersion=2) -> immediate 302 recovery & hotkey promotion re-enabled
        mvc.perform(post("/api/campaigns/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.banVersion").value(2));

        mvc.perform(get("/r/{shortCode}", shortCode))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/hot-landing"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        hotkeyPromotionManager.reconcile(List.of(new HotkeyEntry(shortCode, 500L)));
        assertThat(hotkeyPromotionManager.isHot(shortCode)).isTrue();
    }

    /**
     * Critical Invariant 2:
     * Entry sits in L1 as STALE_HIT while RedisCircuitBreaker is OPEN -> ban MUST strictly override
     * Stale fallback and return 410 Gone (NEVER 302!) without triggering background refresh.
     */
    @Test
    void banStrictlyOverridesL1StaleFallbackEvenWhenRedisCircuitBreakerIsOpen() {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(60), 1),
                isolatedRegistry
        );
        // Trip circuit breaker to OPEN
        RedisCircuitBreaker.Permission p = realBreaker.tryAcquirePermission();
        realBreaker.onFailure(p);
        assertThat(realBreaker.isOpen()).isTrue();

        StringRedisTemplate mockedRedis = mock(StringRedisTemplate.class);
        DefaultCampaignBanRegistry isolatedBanRegistry = new DefaultCampaignBanRegistry(
                mockedRedis,
                JsonMapper.builder().build(),
                realBreaker,
                RiskControlProperties.defaults(),
                isolatedRegistry,
                FIXED_CLOCK
        );
        DefaultHotkeyPromotionManager promotionManager = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), isolatedRegistry, FIXED_CLOCK
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        RouteDistributedLock mockedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1),
                isolatedRegistry
        );
        HotkeyDetector mockedDetector = mock(HotkeyDetector.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realL1,
                mockedBloom,
                mockedL2,
                new RouteSingleflight(new SingleflightProperties(true), isolatedRegistry),
                mockedLock,
                realLimiter,
                realBreaker,
                Runnable::run,
                mockedDetector,
                promotionManager,
                HotkeyProperties.defaults(),
                isolatedBanRegistry,
                isolatedRegistry,
                FIXED_CLOCK,
                ms -> {}
        );

        RouteSnapshot staleActive = new RouteSnapshot(
                77L, 88L, "StaleB01", "wechat", "https://example.com/stale-url",
                "ACTIVE", "ACTIVE", null, null, 0L
        );
        long gen = realL1.currentInvalidationGeneration();
        assertThat(realL1.putIfUnchanged(staleActive, gen)).isTrue();

        // Advance past logical TTL (30s) into STALE_HIT window (30s..330s)
        tickerNanos.addAndGet(Duration.ofSeconds(45).toNanos());
        assertThat(realL1.lookup("StaleB01").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // Apply ban locally while Redis CB is OPEN (note: intentionally NOT evicting L1 first, proving Ban Gate beats STALE_HIT!)
        isolatedBanRegistry.recordBlock(77L, 1L, "stale-override-drill", Instant.now(FIXED_CLOCK));

        assertThatThrownBy(() -> service.resolve("StaleB01"))
                .isInstanceOf(CampaignBlockedException.class)
                .satisfies(ex -> assertThat(((CampaignBlockedException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));

        // L1 entry was defensively evicted, no DB/L2 query occurred, and redirect.blocked incremented
        assertThat(realL1.lookup("StaleB01").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        verify(mockedMapper, never()).selectByShortCode(anyString());
        assertThat(isolatedRegistry.get(DefaultCampaignBanRegistry.REDIRECT_BLOCKED_METRIC).counter().count())
                .isEqualTo(1.0);
    }

    /**
     * Critical Invariant 3:
     * In-flight background refresh carrying pre-ban RouteSnapshot (banVersion=0, ACTIVE) completes
     * AFTER block (banVersion=1) -> backfill to both L2 and L1 MUST be rejected, never resurrecting 302.
     */
    @Test
    void inFlightPreBanBackgroundRefreshIsRejectedAfterBlockAndNeverResurrects302() throws Exception {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        AtomicLong tickerNanos = new AtomicLong(0L);
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry,
                tickerNanos::get,
                max -> 0L
        );
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                isolatedRegistry
        );
        StringRedisTemplate mockedRedis = mock(StringRedisTemplate.class);
        DefaultCampaignBanRegistry isolatedBanRegistry = new DefaultCampaignBanRegistry(
                mockedRedis,
                JsonMapper.builder().build(),
                realBreaker,
                RiskControlProperties.defaults(),
                isolatedRegistry,
                FIXED_CLOCK
        );
        DefaultHotkeyPromotionManager promotionManager = new DefaultHotkeyPromotionManager(
                HotkeyProperties.defaults(), isolatedRegistry, FIXED_CLOCK
        );
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        when(mockedBloom.mightContain("Race0001")).thenReturn(true);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        when(mockedL2.isEnabled()).thenReturn(false);
        when(mockedL2.get("Race0001")).thenReturn(Optional.empty());
        RouteDistributedLock mockedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1),
                isolatedRegistry
        );
        HotkeyDetector mockedDetector = mock(HotkeyDetector.class);

        CountDownLatch dbQueryStarted = new CountDownLatch(1);
        CountDownLatch allowDbReturn = new CountDownLatch(1);

        RouteSnapshot preBanSnapshot = new RouteSnapshot(
                91L, 191L, "Race0001", "douyin", "https://example.com/pre-ban",
                "ACTIVE", "ACTIVE", null, null, 0L
        );
        when(mockedMapper.selectByShortCode("Race0001")).thenAnswer(invocation -> {
            dbQueryStarted.countDown();
            assertThat(allowDbReturn.await(5, TimeUnit.SECONDS)).isTrue();
            return preBanSnapshot;
        });

        ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
        try {
            RedirectService service = new RedirectServiceImpl(
                    mockedMapper,
                    realL1,
                    mockedBloom,
                    mockedL2,
                    new RouteSingleflight(new SingleflightProperties(true), isolatedRegistry),
                    mockedLock,
                    realLimiter,
                    realBreaker,
                    bgExecutor,
                    mockedDetector,
                    promotionManager,
                    HotkeyProperties.defaults(),
                    isolatedBanRegistry,
                    isolatedRegistry,
                    FIXED_CLOCK,
                    ms -> {}
            );

            // Seed L1 with pre-ban snapshot and move into STALE_HIT
            assertThat(realL1.putIfUnchanged(preBanSnapshot, realL1.currentInvalidationGeneration())).isTrue();
            tickerNanos.addAndGet(Duration.ofSeconds(40).toNanos());

            // Pre-ban request hits STALE_HIT and kicks off in-flight background refresh
            assertThat(service.resolve("Race0001").targetUrl()).isEqualTo("https://example.com/pre-ban");
            assertThat(dbQueryStarted.await(5, TimeUnit.SECONDS)).isTrue();

            // While background refresh is mid-flight, campaign 91 is blocked (banVersion=1)
            isolatedBanRegistry.recordBlock(91L, 1L, "mid-refresh-ban", Instant.now(FIXED_CLOCK));

            // Allow in-flight background refresh to return stale pre-ban snapshot (banVersion=0, ACTIVE)
            allowDbReturn.countDown();
            Future<?> drainMarker = bgExecutor.submit(() -> {});
            drainMarker.get(5, TimeUnit.SECONDS);

            // Backfill into BOTH L2 and L1 MUST have been rejected, and L1 MUST be empty
            verify(mockedL2, never()).put(any());
            assertThat(realL1.lookup("Race0001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(isolatedRegistry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                    .tag(RedirectServiceImpl.RESULT_TAG, "discarded").counter().count()).isEqualTo(1.0);

            // Any subsequent request MUST return CampaignBlockedException (410), never 302
            assertThatThrownBy(() -> service.resolve("Race0001"))
                    .isInstanceOf(CampaignBlockedException.class)
                    .satisfies(ex -> assertThat(((CampaignBlockedException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));
        } finally {
            bgExecutor.shutdownNow();
        }
    }

    /**
     * Critical Invariant 5:
     * Stale L2 snapshot carrying old v1 BLOCKED after campaign was unblocked at v2 ACTIVE
     * is detected via banVersion < currentBanVersion, evicted from L2, and reloaded from DB cleanly.
     */
    @Test
    void evictsStaleBlockedL2SnapshotAfterUnblockAndReloadsActiveFromDb() {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry
        );
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                isolatedRegistry
        );
        StringRedisTemplate mockedRedis = mock(StringRedisTemplate.class);
        DefaultCampaignBanRegistry isolatedBanRegistry = new DefaultCampaignBanRegistry(
                mockedRedis,
                JsonMapper.builder().build(),
                realBreaker,
                RiskControlProperties.defaults(),
                isolatedRegistry,
                FIXED_CLOCK
        );
        // Campaign 99 was blocked at v1 and then unblocked at v2
        isolatedBanRegistry.recordBlock(99L, 1L, "temp-ban", Instant.now(FIXED_CLOCK));
        isolatedBanRegistry.recordUnblock(99L, 2L, Instant.now(FIXED_CLOCK).plusSeconds(5));

        RouteSnapshot staleL2Blocked = new RouteSnapshot(
                99L, 199L, "Unblk001", "wechat", "https://example.com/recovered",
                "ACTIVE", "BLOCKED", null, null, 1L
        );
        RouteSnapshot freshDbActive = new RouteSnapshot(
                99L, 199L, "Unblk001", "wechat", "https://example.com/recovered",
                "ACTIVE", "ACTIVE", null, null, 2L
        );

        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        when(mockedBloom.mightContain("Unblk001")).thenReturn(true);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        when(mockedL2.isEnabled()).thenReturn(false);
        when(mockedL2.get("Unblk001")).thenReturn(Optional.of(staleL2Blocked));
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        when(mockedMapper.selectByShortCode("Unblk001")).thenReturn(freshDbActive);
        RouteDistributedLock mockedLock = mock(RouteDistributedLock.class);
        RouteDbBacksourceLimiter realLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1),
                isolatedRegistry
        );

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realL1,
                mockedBloom,
                mockedL2,
                new RouteSingleflight(new SingleflightProperties(true), isolatedRegistry),
                mockedLock,
                realLimiter,
                realBreaker,
                Runnable::run,
                mock(HotkeyDetector.class),
                new DefaultHotkeyPromotionManager(HotkeyProperties.defaults(), isolatedRegistry, FIXED_CLOCK),
                HotkeyProperties.defaults(),
                isolatedBanRegistry,
                isolatedRegistry,
                FIXED_CLOCK,
                ms -> {}
        );

        assertThat(service.resolve("Unblk001").targetUrl()).isEqualTo("https://example.com/recovered");
        verify(mockedL2).evict("Unblk001");
        verify(mockedL2).put(freshDbActive);
        assertThat(isolatedBanRegistry.isBlockedLocally(99L)).isFalse();
        assertThat(isolatedRegistry.get(DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC).counter().count())
                .isGreaterThanOrEqualTo(1.0);
    }

    @Test
    void serviceBlockAndUnblockTransactionsTriggerAfterCommitPurge() {
        long campaignId = insertCampaign("事务联动测试", "ACTIVE");
        insertTrackingLink(campaignId, "weibo", "TxBan001", "https://example.com/tx-ban", "ACTIVE");

        campaignService.block(campaignId, new CampaignBlockRequest("tx-block"));
        assertThat(campaignBanRegistry.isBlockedLocally(campaignId)).isTrue();
        assertThat(campaignBanRegistry.currentBanVersion(campaignId)).isEqualTo(1L);

        campaignService.unblock(campaignId, new CampaignUnblockRequest("ACTIVE"));
        assertThat(campaignBanRegistry.isBlockedLocally(campaignId)).isFalse();
        assertThat(campaignBanRegistry.currentBanVersion(campaignId)).isEqualTo(2L);
    }

    /**
     * Multi-instance unblock convergence:
     * Peer node holds local BLOCKED v1 + short-code fast index -> returns 410 with 0 Redis calls within recheck
     * interval, retains fail-safe 410 during Redis outage without hammering Redis, and converges to 302 once
     * Redis exposes newer unblocked v2 after recheck interval elapses.
     */
    @Test
    @SuppressWarnings("unchecked")
    void peerInstanceConvergesRemoteUnblockAfterRecheckIntervalAndKeepsFailSafe410OnOutage() throws Exception {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        AtomicReference<Instant> nowRef = new AtomicReference<>(FIXED_NOW.atZone(ZONE).toInstant());
        Clock mutableClock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZONE;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return nowRef.get();
            }
        };

        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry
        );
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                isolatedRegistry
        );
        StringRedisTemplate mockedRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> mockedOps = mock(ValueOperations.class);
        when(mockedRedis.opsForValue()).thenReturn(mockedOps);
        JsonMapper mapper = JsonMapper.builder().build();

        DefaultCampaignBanRegistry peerBanRegistry = new DefaultCampaignBanRegistry(
                mockedRedis,
                mapper,
                realBreaker,
                new RiskControlProperties(true, RiskControlProperties.DEFAULT_REDIS_KEY_PREFIX, new RiskControlProperties.Ban(5_000L, 100_000L)),
                isolatedRegistry,
                mutableClock
        );
        peerBanRegistry.applyLocalState(new BanState(105L, true, 1L, "peer-block", nowRef.get()));
        peerBanRegistry.registerBlockedShortCodes(105L, List.of("PeerR001"));

        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        when(mockedBloom.mightContain("PeerR001")).thenReturn(true);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        when(mockedL2.isEnabled()).thenReturn(false);
        when(mockedL2.get("PeerR001")).thenReturn(Optional.empty());
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);
        RouteSnapshot freshDbActive = new RouteSnapshot(
                105L, 205L, "PeerR001", "wechat", "https://example.com/peer-recovered",
                "ACTIVE", "ACTIVE", null, null, 2L
        );
        when(mockedMapper.selectByShortCode("PeerR001")).thenReturn(freshDbActive);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realL1,
                mockedBloom,
                mockedL2,
                new RouteSingleflight(new SingleflightProperties(true), isolatedRegistry),
                mock(RouteDistributedLock.class),
                new RouteDbBacksourceLimiter(new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1), isolatedRegistry),
                realBreaker,
                Runnable::run,
                mock(HotkeyDetector.class),
                new DefaultHotkeyPromotionManager(HotkeyProperties.defaults(), isolatedRegistry, mutableClock),
                HotkeyProperties.defaults(),
                peerBanRegistry,
                isolatedRegistry,
                mutableClock,
                ms -> {}
        );

        // Within recheck interval (+3s): 410 Gone with 0 Redis and 0 DB calls
        nowRef.set(nowRef.get().plusSeconds(3));
        assertThatThrownBy(() -> service.resolve("PeerR001"))
                .isInstanceOf(CampaignBlockedException.class);
        verify(mockedOps, never()).get(anyString());
        verify(mockedMapper, never()).selectByShortCode(anyString());

        // Interval elapsed (+5s total) while Redis is down: fail-safe 410 and timestamp bumped
        when(mockedOps.get("cl:ban:campaign:105"))
                .thenThrow(new RedisConnectionFailureException("temporary outage"));
        nowRef.set(nowRef.get().plusSeconds(2));
        assertThatThrownBy(() -> service.resolve("PeerR001"))
                .isInstanceOf(CampaignBlockedException.class);
        // Next request 2s later does not hammer Redis
        nowRef.set(nowRef.get().plusSeconds(2));
        assertThatThrownBy(() -> service.resolve("PeerR001"))
                .isInstanceOf(CampaignBlockedException.class);
        verify(mockedOps, times(1)).get("cl:ban:campaign:105");

        // Next interval (+5s from outage check): Redis recovered with unblocked v2 -> 302 recovery
        BanState remoteUnblocked = new BanState(105L, false, 2L, null, nowRef.get());
        doReturn(mapper.writeValueAsString(remoteUnblocked))
                .when(mockedOps).get("cl:ban:campaign:105");
        nowRef.set(nowRef.get().plusSeconds(3));
        assertThat(service.resolve("PeerR001").targetUrl()).isEqualTo("https://example.com/peer-recovered");
        assertThat(peerBanRegistry.isBlockedLocally(105L)).isFalse();
        assertThat(peerBanRegistry.blockedShortCodeIndexSize()).isZero();
        verify(mockedOps, times(2)).get("cl:ban:campaign:105");
    }

    /**
     * Stale L2 eviction on blocked L2 hit:
     * When L2 still holds a stale ACTIVE (or older banVersion) snapshot while the campaign is BLOCKED in Redis,
     * handleL2CacheHit MUST evict that stale L2 snapshot in addition to returning 410 and evicting L1/hotkeys.
     */
    @Test
    @SuppressWarnings("unchecked")
    void evictsStaleActiveAndStaleVersionL2SnapshotsOnBlockedL2Hit() throws Exception {
        SimpleMeterRegistry isolatedRegistry = new SimpleMeterRegistry();
        LocalRouteCache realL1 = new LocalRouteCache(
                new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256),
                isolatedRegistry
        );
        RedisCircuitBreaker realBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                isolatedRegistry
        );
        StringRedisTemplate mockedRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> mockedOps = mock(ValueOperations.class);
        when(mockedRedis.opsForValue()).thenReturn(mockedOps);
        JsonMapper mapper = JsonMapper.builder().build();

        DefaultCampaignBanRegistry isolatedBanRegistry = new DefaultCampaignBanRegistry(
                mockedRedis,
                mapper,
                realBreaker,
                RiskControlProperties.defaults(),
                isolatedRegistry,
                FIXED_CLOCK
        );

        when(mockedOps.get("cl:ban:campaign:110"))
                .thenReturn(mapper.writeValueAsString(new BanState(110L, true, 1L, "blocked-v1", FIXED_CLOCK.instant())));
        when(mockedOps.get("cl:ban:campaign:111"))
                .thenReturn(mapper.writeValueAsString(new BanState(111L, true, 2L, "reblocked-v2", FIXED_CLOCK.instant())));

        RouteSnapshot staleActiveL2 = new RouteSnapshot(
                110L, 210L, "StaleA01", "douyin", "https://example.com/stale-active",
                "ACTIVE", "ACTIVE", null, null, 0L
        );
        RouteSnapshot staleVersionBlockedL2 = new RouteSnapshot(
                111L, 211L, "StaleV01", "douyin", "https://example.com/stale-blocked-v1",
                "ACTIVE", "BLOCKED", null, null, 1L
        );

        RouteBloomFilter mockedBloom = mock(RouteBloomFilter.class);
        when(mockedBloom.mightContain("StaleA01")).thenReturn(true);
        when(mockedBloom.mightContain("StaleV01")).thenReturn(true);
        RedisRouteCache mockedL2 = mock(RedisRouteCache.class);
        when(mockedL2.get("StaleA01")).thenReturn(Optional.of(staleActiveL2));
        when(mockedL2.get("StaleV01")).thenReturn(Optional.of(staleVersionBlockedL2));
        RouteSnapshotMapper mockedMapper = mock(RouteSnapshotMapper.class);

        RedirectService service = new RedirectServiceImpl(
                mockedMapper,
                realL1,
                mockedBloom,
                mockedL2,
                new RouteSingleflight(new SingleflightProperties(true), isolatedRegistry),
                mock(RouteDistributedLock.class),
                new RouteDbBacksourceLimiter(new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(20), 1), isolatedRegistry),
                realBreaker,
                Runnable::run,
                mock(HotkeyDetector.class),
                new DefaultHotkeyPromotionManager(HotkeyProperties.defaults(), isolatedRegistry, FIXED_CLOCK),
                HotkeyProperties.defaults(),
                isolatedBanRegistry,
                isolatedRegistry,
                FIXED_CLOCK,
                ms -> {}
        );

        // Case 1: L2 returns stale ACTIVE snapshot while Redis ban key is BLOCKED v1 -> 410 + L2 evicted
        assertThatThrownBy(() -> service.resolve("StaleA01"))
                .isInstanceOf(CampaignBlockedException.class);
        verify(mockedL2).evict("StaleA01");
        assertThat(isolatedBanRegistry.findBlockedStateByShortCode("StaleA01")).isPresent();
        verify(mockedMapper, never()).selectByShortCode(anyString());

        // Case 2: L2 returns stale BLOCKED v1 snapshot while Redis ban key is BLOCKED v2 -> 410 + L2 evicted
        assertThatThrownBy(() -> service.resolve("StaleV01"))
                .isInstanceOf(CampaignBlockedException.class);
        verify(mockedL2).evict("StaleV01");
        assertThat(isolatedBanRegistry.findBlockedStateByShortCode("StaleV01")).isPresent();
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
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
