package com.alksv1.campaignlink.shortlink.service;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.CreateShortLinkRequest;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.shortlink.service.impl.Sha256Base62ShortCodeGenerator;
import com.alksv1.campaignlink.shortlink.service.impl.ShortLinkServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:short_link_service_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=2",
        "spring.datasource.hikari.connection-timeout=1500",
        "management.health.redis.enabled=false",
        "short-link.cache.bloom.warmup-on-startup=false"
})
class ShortLinkServiceTest {

    @Autowired
    private ShortLinkService shortLinkService;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RedisRouteCache redisRouteCache;

    @MockitoBean
    private LocalRouteCache localRouteCache;

    @MockitoBean
    private RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    @MockitoBean
    private RouteBloomFilter routeBloomFilter;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM short_link");
    }

    @Test
    void createsIdempotentlyUnderConcurrentRequestsWithSameRequestId() throws Exception {
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CreateShortLinkRequest request = new CreateShortLinkRequest(
                "concurrent-req-1",
                null,
                "MARKETING",
                "camp-concurrent",
                "https://example.com/活动?k=1",
                null,
                null,
                null
        );

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<ShortLinkResponse>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }
                    return shortLinkService.create(request);
                });
            }
            List<Future<ShortLinkResponse>> futures = new ArrayList<>();
            for (Callable<ShortLinkResponse> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<ShortLinkResponse> responses = new ArrayList<>();
            for (Future<ShortLinkResponse> future : futures) {
                responses.add(future.get(10, TimeUnit.SECONDS));
            }

            Set<Long> uniqueIds = responses.stream().map(ShortLinkResponse::id).collect(Collectors.toSet());
            Set<String> uniqueCodes = responses.stream().map(ShortLinkResponse::shortCode).collect(Collectors.toSet());
            assertThat(uniqueIds).hasSize(1);
            assertThat(uniqueCodes).hasSize(1);
            assertThat(responses.getFirst().targetUrl()).isEqualTo("https://example.com/%E6%B4%BB%E5%8A%A8?k=1");
            assertThat(responses.getFirst().appId()).isEqualTo("default");
            assertThat(responses.getFirst().status()).isEqualTo(ShortLinkStatus.ACTIVE);
            assertThat(responses.getFirst().policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);

            Integer rowCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM short_link", Integer.class);
            assertThat(rowCount).isEqualTo(1);
            verify(routeBloomFilter).add(responses.getFirst().shortCode());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retriesOnShortCodeCollisionAndFailsAfterMaxAttempts() {
        ShortLinkResponse existing = shortLinkService.create(new CreateShortLinkRequest(
                "req-seed", "default", "MARKETING", "camp-1", "https://example.com/seed", null, null, null
        ));
        String collidedCode = existing.shortCode();

        AtomicInteger attempts = new AtomicInteger(0);
        ShortCodeGenerator flakyGenerator = new ShortCodeGenerator() {
            @Override
            public String generate(String seed, String targetUrl) {
                return attempts.incrementAndGet() < 3 ? collidedCode : "RetryOk1";
            }

            @Override
            public String generate(String seed, String targetUrl, String salt) {
                return generate(seed, targetUrl);
            }
        };

        ShortLinkServiceImpl retryService = new ShortLinkServiceImpl(
                shortLinkMapper, flakyGenerator, transactionManager, eventPublisher
        );
        ShortLinkResponse created = retryService.create(new CreateShortLinkRequest(
                "req-retry", "default", "MARKETING", "camp-1", "https://example.com/retry", null, null, null
        ));
        assertThat(created.shortCode()).isEqualTo("RetryOk1");
        assertThat(attempts.get()).isEqualTo(3);

        ShortCodeGenerator alwaysColliding = new ShortCodeGenerator() {
            @Override
            public String generate(String seed, String targetUrl) {
                return collidedCode;
            }

            @Override
            public String generate(String seed, String targetUrl, String salt) {
                return collidedCode;
            }
        };
        ShortLinkServiceImpl failingService = new ShortLinkServiceImpl(
                shortLinkMapper, alwaysColliding, transactionManager, eventPublisher
        );
        assertThatThrownBy(() -> failingService.create(new CreateShortLinkRequest(
                "req-exhaust", "default", "MARKETING", "camp-1", "https://example.com/fail", null, null, null
        ))).isInstanceOf(ShortCodeGenerationException.class);
    }

    @Test
    void ignoresDelayedBlockForLinkCreatedAtNewerCampaignVersion() {
        var link = shortLinkService.create(new CreateShortLinkRequest(
                "req-v2", "default", "MARKETING", "camp-v2", "https://example.com", null, null,
                ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, 2L
        ));
        var result = shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                "default", "MARKETING", "camp-v2", 1L, ShortLinkPolicyStatus.BLOCKED, null, null, false
        ));

        assertThat(result.applied()).isFalse();
        assertThat(result.affectedCount()).isZero();
        var stored = shortLinkService.getByShortCode(link.shortCode());
        assertThat(stored.policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);
        assertThat(stored.syncVersion()).isEqualTo(2L);
        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
    }

    @Test
    void persistsBlockedPolicyImmediatelyOnCreation() {
        var link = shortLinkService.create(new CreateShortLinkRequest(
                "req-draft", "default", "MARKETING", "camp-draft", "https://example.com", null, null,
                ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.BLOCKED, 0L
        ));
        assertThat(shortLinkService.getByShortCode(link.shortCode()).policyStatus())
                .isEqualTo(ShortLinkPolicyStatus.BLOCKED);
    }

    @Test
    void policyOnlyBlockAndUnblockPreserveShorterLinkWindow() {
        var start = LocalDateTime.of(2026, 7, 1, 0, 0);
        var link = shortLinkService.create(new CreateShortLinkRequest(
                "req-window", "default", "MARKETING", "camp-window", "https://example.com",
                start.plusHours(1), start.plusDays(1), ShortLinkStatus.ACTIVE
        ));
        shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                "default", "MARKETING", "camp-window", 1L, ShortLinkPolicyStatus.BLOCKED, start, start.plusDays(10), false
        ));
        var blocked = shortLinkService.getByShortCode(link.shortCode());
        assertThat(blocked.policyStatus()).isEqualTo(ShortLinkPolicyStatus.BLOCKED);
        assertThat(blocked.validUntil()).isEqualTo(link.validUntil());

        shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                "default", "MARKETING", "camp-window", 2L, ShortLinkPolicyStatus.NORMAL, start, start.plusDays(10), false
        ));
        var unblocked = shortLinkService.getByShortCode(link.shortCode());
        assertThat(unblocked.policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);
        assertThat(unblocked.validFrom()).isEqualTo(link.validFrom());
        assertThat(unblocked.validUntil()).isEqualTo(link.validUntil());
    }

    @Test
    void updatesBeforeCollectingCodesAtTheAppliedVersionForInvalidation() {
        var mapper = mock(ShortLinkMapper.class);
        var events = mock(ApplicationEventPublisher.class);
        var service = new ShortLinkServiceImpl(mapper, mock(ShortCodeGenerator.class), transactionManager, events);
        when(mapper.batchSyncPolicy("default", "MARKETING", "camp", 3L, "BLOCKED", null, null, false))
                .thenReturn(2);
        var codes = List.of("Existing", "Inserted");
        when(mapper.findShortCodesBySyncVersion("default", "MARKETING", "camp", 3L)).thenReturn(codes);

        service.batchSyncPolicy(new BatchSyncPolicyRequest(
                "default", "MARKETING", "camp", 3L, ShortLinkPolicyStatus.BLOCKED, null, null, false
        ));

        InOrder order = inOrder(mapper, events);
        order.verify(mapper).batchSyncPolicy("default", "MARKETING", "camp", 3L, "BLOCKED", null, null, false);
        order.verify(mapper).findShortCodesBySyncVersion("default", "MARKETING", "camp", 3L);
        order.verify(events).publishEvent(RouteCacheInvalidationEvent.batch(codes, "policy_sync:BLOCKED"));
    }

    @Test
    void batchSyncPreservesDisabledStatusEnforcesMonotonicVersionAndAvoidsPoolDeadlock() throws Exception {
        ShortLinkResponse link1 = shortLinkService.create(new CreateShortLinkRequest(
                "req-b1", "default", "MARKETING", "camp-batch", "https://example.com/1", null, null, ShortLinkStatus.ACTIVE
        ));
        ShortLinkResponse link2 = shortLinkService.create(new CreateShortLinkRequest(
                "req-b2", "default", "MARKETING", "camp-batch", "https://example.com/2", null, null, ShortLinkStatus.DISABLED
        ));

        // Occupy 3 of 4 connections so only 1 remains available during batchSync + AFTER_COMMIT
        try (Connection c1 = dataSource.getConnection();
             Connection c2 = dataSource.getConnection();
             Connection c3 = dataSource.getConnection()) {
            BatchSyncPolicyResponse blockResp = shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                    "default", "MARKETING", "camp-batch", 1L, ShortLinkPolicyStatus.BLOCKED, null, null, false
            ));
            assertThat(blockResp.applied()).isTrue();
            assertThat(blockResp.affectedCount()).isEqualTo(2);

            BatchSyncPolicyResponse staleResp = shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                    "default", "MARKETING", "camp-batch", 1L, ShortLinkPolicyStatus.NORMAL, null, null, false
            ));
            assertThat(staleResp.applied()).isFalse();
            assertThat(staleResp.affectedCount()).isZero();

            LocalDateTime start = LocalDateTime.of(2026, 7, 1, 0, 0, 0);
            LocalDateTime end = LocalDateTime.of(2026, 7, 31, 0, 0, 0);
            BatchSyncPolicyResponse unblockResp = shortLinkService.batchSyncPolicy(new BatchSyncPolicyRequest(
                    "default", "MARKETING", "camp-batch", 2L, ShortLinkPolicyStatus.NORMAL, start, end, true
            ));
            assertThat(unblockResp.applied()).isTrue();
            assertThat(unblockResp.affectedCount()).isEqualTo(2);
        }

        ShortLinkResponse after1 = shortLinkService.getByShortCode(link1.shortCode());
        ShortLinkResponse after2 = shortLinkService.getByShortCode(link2.shortCode());
        assertThat(after1.status()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(after1.policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);
        assertThat(after1.syncVersion()).isEqualTo(2L);
        assertThat(after1.validFrom()).isEqualTo(LocalDateTime.of(2026, 7, 1, 0, 0, 0));

        // Link #2 MUST remain DISABLED after policy unblock!
        assertThat(after2.status()).isEqualTo(ShortLinkStatus.DISABLED);
        assertThat(after2.policyStatus()).isEqualTo(ShortLinkPolicyStatus.NORMAL);
        assertThat(after2.syncVersion()).isEqualTo(2L);

        InOrder order = inOrder(redisRouteCache, localRouteCache, invalidationBroadcaster);
        order.verify(redisRouteCache).evictAll(anyCollection());
        order.verify(localRouteCache).evictAll(anyCollection());
        order.verify(invalidationBroadcaster).publish(anyCollection());
    }

    @Test
    void evictsCachesOnlyAfterCommitAndNotOnRollback() {
        ShortLinkResponse created = shortLinkService.create(new CreateShortLinkRequest(
                "req-tx", "default", "MARKETING", "camp-tx", "https://example.com/old", null, null, null
        ));
        String code = created.shortCode();

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> txTemplate.executeWithoutResult(status -> {
            shortLinkService.updateTargetUrl(code, "https://example.com/rolled-back");
            throw new IllegalStateException("force rollback");
        })).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(redisRouteCache, localRouteCache, invalidationBroadcaster);
        assertThat(shortLinkService.getByShortCode(code).targetUrl()).isEqualTo("https://example.com/old");

        // Even when L2 Redis eviction throws, L1 eviction and Pub/Sub still run and write succeeds
        doThrow(new RuntimeException("redis down")).when(redisRouteCache).evict(code);
        ShortLinkResponse updated = shortLinkService.updateStatus(code, ShortLinkStatus.DISABLED);
        assertThat(updated.status()).isEqualTo(ShortLinkStatus.DISABLED);
        verify(redisRouteCache).evict(code);
        verify(localRouteCache).evict(code);
        verify(invalidationBroadcaster).publish(List.of(code));
    }

    @Test
    void validatesArgumentsAndGeneratesDeterministicSaltedShortCodes() {
        assertThatThrownBy(() -> shortLinkService.create(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shortLinkService.create(new CreateShortLinkRequest(
                "bad-version", null, "MARKETING", "camp", "https://example.com", null, null, null, null, -1L
        ))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shortLinkService.getByShortCode("bad")).isInstanceOf(ShortLinkNotFoundException.class);
        assertThatThrownBy(() -> shortLinkService.getByShortCode("NoSuch01")).isInstanceOf(ShortLinkNotFoundException.class);
        assertThatThrownBy(() -> shortLinkService.updateTargetUrl("NoSuch01", "https://example.com/v2"))
                .isInstanceOf(ShortLinkNotFoundException.class);
        assertThatThrownBy(() -> shortLinkService.updateTargetUrl("NoSuch01", "http://127.0.0.1/bad"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shortLinkService.updateStatus("NoSuch01", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shortLinkService.updateStatus("NoSuch01", ShortLinkStatus.DISABLED))
                .isInstanceOf(ShortLinkNotFoundException.class);
        assertThatThrownBy(() -> shortLinkService.batchSyncPolicy(null))
                .isInstanceOf(IllegalArgumentException.class);

        Sha256Base62ShortCodeGenerator generator = new Sha256Base62ShortCodeGenerator();
        String c1 = generator.generate("default:MARKETING:1", "https://example.com/a", "salt-1");
        String c2 = generator.generate("default:MARKETING:1", "https://example.com/a", "salt-1");
        String c3 = generator.generate("default:MARKETING:1", "https://example.com/a", "salt-2");
        assertThat(c1).isEqualTo(c2).hasSize(8).isNotEqualTo(c3);
    }
}
