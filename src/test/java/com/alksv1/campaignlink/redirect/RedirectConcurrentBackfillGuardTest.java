package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_backfill_guard;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=true",
        "campaign-link.cache.l1.logical-expire-enabled=true",
        "campaign-link.cache.l2.enabled=true",
        "campaign-link.cache.invalidation-pubsub.enabled=false"
})
@AutoConfigureMockMvc
@Import(RedirectConcurrentBackfillGuardTest.HookConfig.class)
class RedirectConcurrentBackfillGuardTest {

    private static final AtomicReference<Consumer<String>> AFTER_DB_READ_HOOK = new AtomicReference<>();

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private RedisRouteCache redisRouteCache;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private StringRedisTemplate stringRedisTemplate;

    @MockitoBean
    private RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    private final Map<String, String> redisStore = new ConcurrentHashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        AFTER_DB_READ_HOOK.set(null);
        redisStore.clear();

        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(invocation -> {
            synchronized (redisStore) {
                return redisStore.get(invocation.getArgument(0, String.class));
            }
        });
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenAnswer(invocation -> {
                    List<String> keys = invocation.getArgument(1);
                    synchronized (redisStore) {
                        redisStore.remove(keys.get(0));
                        long next = Long.parseLong(redisStore.getOrDefault(keys.get(1), "0")) + 1L;
                        redisStore.put(keys.get(1), Long.toString(next));
                        return next;
                    }
                });
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> {
                    List<String> keys = invocation.getArgument(1);
                    String payload = invocation.getArgument(2, String.class);
                    long expected = Long.parseLong(invocation.getArgument(4, String.class));
                    synchronized (redisStore) {
                        long current = Long.parseLong(redisStore.getOrDefault(keys.get(1), "0"));
                        if (current != expected) {
                            return 0L;
                        }
                        redisStore.put(keys.get(0), payload);
                        return 1L;
                    }
                });
    }

    @AfterEach
    void tearDown() {
        AFTER_DB_READ_HOOK.set(null);
        redisStore.clear();
        jdbcTemplate.update("DELETE FROM click_stats_minute");
        jdbcTemplate.update("DELETE FROM click_batch_dedup");
        jdbcTemplate.update("DELETE FROM click_event");
        jdbcTemplate.update("DELETE FROM tracking_link");
        jdbcTemplate.update("DELETE FROM short_link");
        jdbcTemplate.update("DELETE FROM campaign");
    }

    @Test
    void preventsStaleActiveBackfillIntoL1AndStatefulL2AfterConcurrentCampaignBlock() throws Exception {
        long campaignId = insertCampaign("并发回填保护活动", "ACTIVE");
        String shortCode = "Guard001";
        insertTrackingLink(campaignId, "douyin", shortCode, "https://example.com/guard-landing", "ACTIVE");
        localRouteCache.evict(shortCode);

        double l1SkippedBefore = counterValue(LocalRouteCache.BACKFILL_SKIPPED_METRIC);

        CountDownLatch dbReadFinished = new CountDownLatch(1);
        CountDownLatch allowBackfill = new CountDownLatch(1);
        AFTER_DB_READ_HOOK.set(code -> {
            if (shortCode.equals(code)) {
                AFTER_DB_READ_HOOK.set(null);
                dbReadFinished.countDown();
                awaitLatch(allowBackfill);
            }
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // Request A misses L1 & L2, reads ACTIVE from DB, and pauses before writing caches
            Future<MvcResult> requestAFuture = executor.submit(
                    () -> mvc.perform(get("/r/{shortCode}", shortCode)).andReturn()
            );
            assertThat(dbReadFinished.await(5, TimeUnit.SECONDS)).isTrue();

            // Admin blocks campaign -> AFTER_COMMIT runs RouteCacheInvalidationListener (evict L2 -> evict L1 -> Pub/Sub)
            mvc.perform(post("/api/campaigns/{id}/block", campaignId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"reason":"concurrent-backfill-race"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("BLOCKED"));

            verify(invalidationBroadcaster).publish(List.of(shortCode));
            assertThat(redisStore.get("cl:route:inv:{" + shortCode + "}")).isEqualTo("1");

            // Release Request A -> finishes without polluting L1 or stateful L2
            allowBackfill.countDown();
            MvcResult requestAResult = requestAFuture.get(5, TimeUnit.SECONDS);
            assertThat(requestAResult.getResponse().getStatus()).isEqualTo(302);

            assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(redisRouteCache.get(shortCode)).isEmpty();
            assertThat(redisStore).doesNotContainKey("cl:route:{" + shortCode + "}");
            assertThat(counterValue(LocalRouteCache.BACKFILL_SKIPPED_METRIC) - l1SkippedBefore).isEqualTo(1.0);

            // The very next GET /r/{shortCode} reads BLOCKED from DB and returns 410 CAMPAIGN_BLOCKED
            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

            // Even after clearing only L1, stateful L2 holds BLOCKED (never stale ACTIVE) -> still 410, NOT 302
            localRouteCache.evict(shortCode);
            assertThat(redisRouteCache.get(shortCode))
                    .isPresent()
                    .get()
                    .extracting(RouteSnapshot::status)
                    .isEqualTo(ShortLinkStatus.BLOCKED);

            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        } finally {
            allowBackfill.countDown();
            executor.shutdownNow();
            localRouteCache.evict(shortCode);
        }
    }

    @Test
    void preventsStaleBackfillWhenPeerInstanceInvalidatesOnlyRedisL2BeforePubSubArrives() throws Exception {
        long campaignId = insertCampaign("跨实例L2失效保护活动", "ACTIVE");
        String shortCode = "PeerL201";
        insertTrackingLink(campaignId, "wechat", shortCode, "https://example.com/peer-landing", "ACTIVE");
        localRouteCache.evict(shortCode);

        double l2SkippedBefore = counterValue(RedisRouteCache.BACKFILL_SKIPPED_METRIC);

        CountDownLatch dbReadFinished = new CountDownLatch(1);
        CountDownLatch allowBackfill = new CountDownLatch(1);
        AFTER_DB_READ_HOOK.set(code -> {
            if (shortCode.equals(code)) {
                AFTER_DB_READ_HOOK.set(null);
                dbReadFinished.countDown();
                awaitLatch(allowBackfill);
            }
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<MvcResult> requestAFuture = executor.submit(
                    () -> mvc.perform(get("/r/{shortCode}", shortCode)).andReturn()
            );
            assertThat(dbReadFinished.await(5, TimeUnit.SECONDS)).isTrue();

            // Simulate another instance committing BLOCKED in short_link and evicting shared Redis L2 before Pub/Sub arrives locally
            jdbcTemplate.update(
                    "UPDATE short_link SET status = 'BLOCKED', status_reason = 'CAMPAIGN_BLOCKED' WHERE short_code = ?",
                    shortCode
            );
            redisRouteCache.evict(shortCode);
            assertThat(redisStore.get("cl:route:inv:{" + shortCode + "}")).isEqualTo("1");

            allowBackfill.countDown();
            MvcResult requestAResult = requestAFuture.get(5, TimeUnit.SECONDS);
            assertThat(requestAResult.getResponse().getStatus()).isEqualTo(302);

            // Redis Lua rejects stale write -> neither stateful L2 nor local L1 is polluted
            assertThat(counterValue(RedisRouteCache.BACKFILL_SKIPPED_METRIC) - l2SkippedBefore).isEqualTo(1.0);
            assertThat(redisRouteCache.get(shortCode)).isEmpty();
            assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

            localRouteCache.evict(shortCode);
            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));
        } finally {
            allowBackfill.countDown();
            executor.shutdownNow();
            localRouteCache.evict(shortCode);
        }
    }

    @Test
    void evictingOneShortCodeDoesNotBlockConcurrentBackfillOfUnrelatedShortCodeInDifferentStripe() throws Exception {
        long campaignA = insertCampaign("待封禁活动A", "ACTIVE");
        long campaignB = insertCampaign("正常活动B", "ACTIVE");
        String codeA = "StripeA1";
        String codeB = "StripeA2";
        assertThat((codeA.hashCode() & 0x7fffffff) % 256)
                .isNotEqualTo((codeB.hashCode() & 0x7fffffff) % 256);

        insertTrackingLink(campaignA, "douyin", codeA, "https://example.com/a", "ACTIVE");
        insertTrackingLink(campaignB, "wechat", codeB, "https://example.com/b", "ACTIVE");
        localRouteCache.evictAll(List.of(codeA, codeB));

        double l1SkippedBefore = counterValue(LocalRouteCache.BACKFILL_SKIPPED_METRIC);
        double l2SkippedBefore = counterValue(RedisRouteCache.BACKFILL_SKIPPED_METRIC);

        CountDownLatch dbReadBFinished = new CountDownLatch(1);
        CountDownLatch allowBackfillB = new CountDownLatch(1);
        AFTER_DB_READ_HOOK.set(code -> {
            if (codeB.equals(code)) {
                AFTER_DB_READ_HOOK.set(null);
                dbReadBFinished.countDown();
                awaitLatch(allowBackfillB);
            }
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // Request B queries DB for unrelated codeB and pauses before backfill
            Future<MvcResult> requestBFuture = executor.submit(
                    () -> mvc.perform(get("/r/{shortCode}", codeB)).andReturn()
            );
            assertThat(dbReadBFinished.await(5, TimeUnit.SECONDS)).isTrue();

            // Admin blocks campaignA (evicts codeA only)
            mvc.perform(post("/api/campaigns/{id}/block", campaignA)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"reason":"unrelated-campaign-block"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("BLOCKED"));

            // Release Request B -> codeB backfills cleanly into BOTH L1 and stateful L2
            allowBackfillB.countDown();
            MvcResult requestBResult = requestBFuture.get(5, TimeUnit.SECONDS);
            assertThat(requestBResult.getResponse().getStatus()).isEqualTo(302);

            LocalRouteCache.LookupResult cachedB = localRouteCache.lookup(codeB);
            assertThat(cachedB.status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
            assertThat(cachedB.snapshot().targetUrl()).isEqualTo("https://example.com/b");
            assertThat(redisRouteCache.get(codeB))
                    .isPresent()
                    .get()
                    .extracting(RouteSnapshot::targetUrl)
                    .isEqualTo("https://example.com/b");
            assertThat(counterValue(LocalRouteCache.BACKFILL_SKIPPED_METRIC) - l1SkippedBefore).isZero();
            assertThat(counterValue(RedisRouteCache.BACKFILL_SKIPPED_METRIC) - l2SkippedBefore).isZero();
        } finally {
            allowBackfillB.countDown();
            executor.shutdownNow();
            localRouteCache.evictAll(List.of(codeA, codeB));
        }
    }

    private double counterValue(String metricName) {
        return meterRegistry.get(metricName).counter().count();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for backfill latch");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for backfill latch", exception);
        }
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
        Campaign campaign = campaignMapper.selectById(campaignId);
        MarketingShortLinkStateResolver.ResolvedState resolved =
                MarketingShortLinkStateResolver.resolve(campaign.getStatus(), status);
        ShortLink shortLink = new ShortLink();
        shortLink.setShortCode(shortCode);
        shortLink.setTargetUrl(targetUrl);
        shortLink.setStatus(resolved.status());
        shortLink.setStatusReason(resolved.statusReason());
        shortLink.setValidFrom(campaign.getStartAt());
        shortLink.setValidUntil(campaign.getEndAt());
        shortLink.setAppId("campaign-link");
        shortLink.setBizType("MARKETING");
        shortLink.setBizId(String.valueOf(campaignId));
        shortLink.setSyncVersion(campaign.getSyncVersion());
        shortLinkMapper.insert(shortLink);

        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
        return link.getId();
    }

    @TestConfiguration
    static class HookConfig {

        @Bean
        static BeanPostProcessor shortLinkCoreServiceHookPostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof ShortLinkCoreService delegate) {
                        return new ShortLinkCoreService() {
                            @Override
                            public ShortLink createShortLink(CreateShortLinkCommand command) {
                                return delegate.createShortLink(command);
                            }

                            @Override
                            public ShortLink updateStatus(String shortCode, ShortLinkStatus status) {
                                return delegate.updateStatus(shortCode, status);
                            }

                            @Override
                            public ShortLink updateStatus(String shortCode, ShortLinkStatus status, String statusReason) {
                                return delegate.updateStatus(shortCode, status, statusReason);
                            }

                            @Override
                            public List<String> batchSyncByBiz(String bizType, String bizId, BatchSyncShortLinkCommand command) {
                                return delegate.batchSyncByBiz(bizType, bizId, command);
                            }

                            @Override
                            public Optional<ShortLink> findByShortCode(String shortCode) {
                                Optional<ShortLink> result = delegate.findByShortCode(shortCode);
                                Consumer<String> hook = AFTER_DB_READ_HOOK.get();
                                if (hook != null) {
                                    hook.accept(shortCode);
                                }
                                return result;
                            }

                            @Override
                            public List<ShortLink> findShortCodePageAfterId(long afterId, int limit) {
                                return delegate.findShortCodePageAfterId(afterId, limit);
                            }
                        };
                    }
                    return bean;
                }
            };
        }
    }
}
