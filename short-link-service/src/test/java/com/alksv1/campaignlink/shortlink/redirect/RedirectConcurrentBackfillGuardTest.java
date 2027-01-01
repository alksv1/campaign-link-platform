package com.alksv1.campaignlink.shortlink.redirect;

import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_backfill_guard;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "short-link.internal-auth.token=guard-token",
        "short-link.cache.bloom.enabled=false",
        "short-link.cache.l1.enabled=true",
        "short-link.cache.l1.logical-expire-enabled=true",
        "short-link.cache.l2.enabled=true",
        "short-link.cache.invalidation-pubsub.enabled=false"
})
@AutoConfigureMockMvc
@Import(RedirectConcurrentBackfillGuardTest.HookConfig.class)
class RedirectConcurrentBackfillGuardTest {

    private static final String TOKEN = "guard-token";
    private static final AtomicReference<Consumer<String>> AFTER_DB_READ_HOOK = new AtomicReference<>();

    @Autowired
    private MockMvc mvc;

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
        jdbcTemplate.update("DELETE FROM short_link");
    }

    @Test
    void preventsStaleBackfillAfterConcurrentPolicyBlock() throws Exception {
        String shortCode = "Guard001";
        insertLink("req-g1", shortCode, "https://example.com/guard-v1", "camp-g1");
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
            Future<MvcResult> requestAFuture = executor.submit(() -> mvc.perform(get("/r/{shortCode}", shortCode)).andReturn());
            assertThat(dbReadFinished.await(5, TimeUnit.SECONDS)).isTrue();

            blockPolicy("camp-g1");

            verify(invalidationBroadcaster).publish(List.of(shortCode));
            assertThat(redisStore.get("sl:route:inv:{" + shortCode + "}")).isEqualTo("1");

            allowBackfill.countDown();
            assertThat(requestAFuture.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(302);

            assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
            assertThat(redisRouteCache.get(shortCode)).isEmpty();
            assertThat(counterValue(LocalRouteCache.BACKFILL_SKIPPED_METRIC) - l1SkippedBefore).isEqualTo(1.0);

            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                    .andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));

            // Clear L1 -> L2 holds BLOCKED (never stale ACTIVE) -> still 410
            localRouteCache.evict(shortCode);
            assertThat(redisRouteCache.get(shortCode))
                    .isPresent()
                    .get()
                    .extracting(RouteSnapshot::policyStatus)
                    .isEqualTo(ShortLinkPolicyStatus.BLOCKED);

            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));
        } finally {
            allowBackfill.countDown();
            executor.shutdownNow();
            localRouteCache.evict(shortCode);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "reproduceLateFollower", matches = "true",
            disabledReason = "Known Singleflight race. Enable by default with the invalidation fix.")
    void requestStartingAfterBlockMustNotShareThePreBlockResult() throws Exception {
        String code = "Late0001";
        insertLink("req-late", code, "https://example.com/old", "late");
        CountDownLatch readFinished = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        AFTER_DB_READ_HOOK.set(shortCode -> {
            if (code.equals(shortCode)) {
                AFTER_DB_READ_HOOK.set(null);
                readFinished.countDown();
                awaitLatch(releaseRead);
            }
        });

        var coalesced = meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter();
        double before = coalesced.count();
        try (var pool = Executors.newFixedThreadPool(2)) {
            try {
                var original = pool.submit(() -> mvc.perform(get("/r/{code}", code)).andReturn());
                assertThat(readFinished.await(5, TimeUnit.SECONDS)).isTrue();
                blockPolicy("late");

                var late = pool.submit(() -> mvc.perform(get("/r/{code}", code)));
                // A new load can finish independently. A follower of the old load waits for release.
                await().atMost(3, TimeUnit.SECONDS).until(() -> late.isDone() || coalesced.count() > before);
                releaseRead.countDown();
                original.get(5, TimeUnit.SECONDS);
                late.get(5, TimeUnit.SECONDS)
                        .andExpect(status().isGone())
                        .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                        .andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));
            } finally {
                releaseRead.countDown();
            }
        } finally {
            localRouteCache.evict(code);
        }
    }

    private void blockPolicy(String bizId) throws Exception {
        mvc.perform(post("/internal/v1/links/batch-sync")
                        .header(InternalHeaders.INTERNAL_TOKEN, TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "appId": "default",
                                  "bizType": "MARKETING",
                                  "bizId": "%s",
                                  "syncVersion": 1,
                                  "policyStatus": "BLOCKED"
                                }
                                """.formatted(bizId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.applied").value(true));
    }

    @Test
    void preventsStaleBackfillAfterConcurrentHotUpdateTargetUrl() throws Exception {
        String shortCode = "HotUrl01";
        insertLink("req-hot1", shortCode, "https://example.com/old-url", "camp-hot");
        localRouteCache.evict(shortCode);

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
            Future<MvcResult> requestAFuture = executor.submit(() -> mvc.perform(get("/r/{shortCode}", shortCode)).andReturn());
            assertThat(dbReadFinished.await(5, TimeUnit.SECONDS)).isTrue();

            mvc.perform(put("/internal/v1/links/{shortCode}/target-url", shortCode)
                            .header(InternalHeaders.INTERNAL_TOKEN, TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"targetUrl":"https://example.com/new-url"}
                                    """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.targetUrl").value("https://example.com/new-url"));

            allowBackfill.countDown();
            MvcResult staleRequestResult = requestAFuture.get(5, TimeUnit.SECONDS);
            assertThat(staleRequestResult.getResponse().getStatus()).isEqualTo(302);
            assertThat(staleRequestResult.getResponse().getHeader(HttpHeaders.LOCATION))
                    .isEqualTo("https://example.com/old-url");

            // Neither L1 nor L2 was polluted with old-url; next request immediately serves new-url
            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isFound())
                    .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/new-url"));
        } finally {
            allowBackfill.countDown();
            executor.shutdownNow();
            localRouteCache.evict(shortCode);
        }
    }

    @Test
    void preventsStaleBackfillWhenPeerInstanceEvictsOnlyRedisL2BeforePubSubArrives() throws Exception {
        String shortCode = "PeerL201";
        insertLink("req-peer", shortCode, "https://example.com/peer", "camp-peer");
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
            Future<MvcResult> requestAFuture = executor.submit(() -> mvc.perform(get("/r/{shortCode}", shortCode)).andReturn());
            assertThat(dbReadFinished.await(5, TimeUnit.SECONDS)).isTrue();

            jdbcTemplate.update("UPDATE short_link SET policy_status = 'BLOCKED' WHERE short_code = ?", shortCode);
            redisRouteCache.evict(shortCode);

            allowBackfill.countDown();
            assertThat(requestAFuture.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(302);

            assertThat(counterValue(RedisRouteCache.BACKFILL_SKIPPED_METRIC) - l2SkippedBefore).isEqualTo(1.0);
            assertThat(redisRouteCache.get(shortCode)).isEmpty();
            assertThat(localRouteCache.lookup(shortCode).status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

            mvc.perform(get("/r/{shortCode}", shortCode))
                    .andExpect(status().isGone())
                    .andExpect(jsonPath("$.code").value("SHORT_LINK_BLOCKED"));
        } finally {
            allowBackfill.countDown();
            executor.shutdownNow();
            localRouteCache.evict(shortCode);
        }
    }

    @Test
    void evictingCodeInOneStripeDoesNotBlockBackfillOfUnrelatedStripe() throws Exception {
        String codeA = "StripeA1";
        String codeB = "StripeA2";
        assertThat((codeA.hashCode() & 0x7fffffff) % 256)
                .isNotEqualTo((codeB.hashCode() & 0x7fffffff) % 256);

        insertLink("req-sa", codeA, "https://example.com/a", "camp-a");
        insertLink("req-sb", codeB, "https://example.com/b", "camp-b");
        localRouteCache.evictAll(List.of(codeA, codeB));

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
            Future<MvcResult> requestBFuture = executor.submit(() -> mvc.perform(get("/r/{shortCode}", codeB)).andReturn());
            assertThat(dbReadBFinished.await(5, TimeUnit.SECONDS)).isTrue();

            mvc.perform(post("/internal/v1/links/batch-sync")
                            .header(InternalHeaders.INTERNAL_TOKEN, TOKEN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "appId": "default",
                                      "bizType": "MARKETING",
                                      "bizId": "camp-a",
                                      "syncVersion": 1,
                                      "policyStatus": "BLOCKED"
                                    }
                                    """))
                    .andExpect(status().isOk());

            allowBackfillB.countDown();
            assertThat(requestBFuture.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(302);
            assertThat(localRouteCache.lookup(codeB).status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
            assertThat(redisRouteCache.get(codeB)).isPresent();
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

    private void insertLink(String requestId, String shortCode, String targetUrl, String bizId) {
        ShortLink link = new ShortLink();
        link.setRequestId(requestId);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus("ACTIVE");
        link.setPolicyStatus("NORMAL");
        link.setAppId("default");
        link.setBizType("MARKETING");
        link.setBizId(bizId);
        link.setSyncVersion(0L);
        shortLinkMapper.insert(link);
    }

    @TestConfiguration
    static class HookConfig {

        @Bean
        static BeanPostProcessor shortLinkMapperHookPostProcessor() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) {
                    if (bean instanceof ShortLinkMapper delegate) {
                        return Proxy.newProxyInstance(
                                ShortLinkMapper.class.getClassLoader(),
                                new Class<?>[]{ShortLinkMapper.class},
                                (proxy, method, args) -> {
                                    Object result = method.invoke(delegate, args);
                                    if ("findByShortCode".equals(method.getName()) && args != null && args.length == 1) {
                                        Consumer<String> hook = AFTER_DB_READ_HOOK.get();
                                        if (hook != null && args[0] instanceof String code) {
                                            hook.accept(code);
                                        }
                                    }
                                    return result;
                                }
                        );
                    }
                    return bean;
                }
            };
        }
    }
}
