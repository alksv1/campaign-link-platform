package com.alksv1.campaignlink.risk;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.risk.config.RiskControlProperties;
import com.alksv1.campaignlink.risk.model.BanState;
import com.alksv1.campaignlink.risk.service.CampaignBanSyncRunner;
import com.alksv1.campaignlink.risk.service.impl.DefaultCampaignBanRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CampaignBanRegistryTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-15T04:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneId.of("Asia/Shanghai"));

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private CampaignMapper campaignMapper;

    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;
    private JsonMapper jsonMapper;
    private DefaultCampaignBanRegistry registry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry
        );
        jsonMapper = JsonMapper.builder().build();
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        registry = new DefaultCampaignBanRegistry(
                stringRedisTemplate,
                jsonMapper,
                circuitBreaker,
                RiskControlProperties.defaults(),
                meterRegistry,
                FIXED_CLOCK
        );
    }

    @Test
    void enforcesMonotonicVersionGuardAndRejectsStaleDowngrades() {
        // v1 block applied
        assertThat(registry.applyLocalState(new BanState(10L, true, 1L, "fraud", FIXED_INSTANT))).isTrue();
        assertThat(registry.isBlockedLocally(10L)).isTrue();
        assertThat(registry.currentBanVersion(10L)).isEqualTo(1L);
        assertThat(registry.activeBlockedCount()).isEqualTo(1);

        // same-version v1 unblock must be rejected
        assertThat(registry.applyLocalState(new BanState(10L, false, 1L, null, FIXED_INSTANT))).isFalse();
        assertThat(registry.isBlockedLocally(10L)).isTrue();
        assertThat(staleRejectedCount()).isEqualTo(1.0);

        // v2 unblock applied
        assertThat(registry.applyLocalState(new BanState(10L, false, 2L, null, FIXED_INSTANT.plusSeconds(5)))).isTrue();
        assertThat(registry.isBlockedLocally(10L)).isFalse();
        assertThat(registry.currentBanVersion(10L)).isEqualTo(2L);
        assertThat(registry.activeBlockedCount()).isZero();

        // stale v1 block arriving out of order must be rejected and campaign stays unblocked
        assertThat(registry.applyLocalState(new BanState(10L, true, 1L, "stale-fraud", FIXED_INSTANT))).isFalse();
        assertThat(registry.isBlockedLocally(10L)).isFalse();
        assertThat(registry.currentBanVersion(10L)).isEqualTo(2L);
        assertThat(staleRejectedCount()).isEqualTo(2.0);
        assertThat(registry.isBlocked(10L, "BLOCKED", 1L)).isFalse();

        // v3 re-block succeeds
        assertThat(registry.applyLocalState(new BanState(10L, true, 3L, "repeat-violation", FIXED_INSTANT.plusSeconds(10)))).isTrue();
        assertThat(registry.isBlockedLocally(10L)).isTrue();
        assertThat(registry.isBlocked(10L, "ACTIVE", 0L)).isTrue();
        assertThat(registry.activeBlockedCount()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void writesVersionedLuaToRedisRecordsOperationsAndHandlesStaleRedisRejections() {
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("cl:ban:campaign:42")), eq("1"), eq("1"), any(String.class)))
                .thenReturn(1L);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("cl:ban:campaign:42")), eq("2"), eq("0"), any(String.class)))
                .thenReturn(0L);

        registry.recordBlock(42L, 1L, "risk-rule-1", FIXED_INSTANT);
        assertThat(registry.isBlockedLocally(42L)).isTrue();
        assertThat(meterRegistry.get(DefaultCampaignBanRegistry.BAN_OPERATIONS_METRIC)
                .tag(DefaultCampaignBanRegistry.ACTION_TAG, DefaultCampaignBanRegistry.ACTION_BLOCK)
                .counter().count()).isEqualTo(1.0);
        assertThat(staleRejectedCount()).isZero();

        registry.recordUnblock(42L, 2L, FIXED_INSTANT.plusSeconds(10));
        assertThat(registry.isBlockedLocally(42L)).isFalse();
        assertThat(meterRegistry.get(DefaultCampaignBanRegistry.BAN_OPERATIONS_METRIC)
                .tag(DefaultCampaignBanRegistry.ACTION_TAG, DefaultCampaignBanRegistry.ACTION_UNBLOCK)
                .counter().count()).isEqualTo(1.0);
        // Lua returned 0 indicating Redis already held a newer version
        assertThat(staleRejectedCount()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsOpenWhenRedisFailsOrCircuitBreakerIsOpenWhileKeepingLocalBanActive() {
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        // 2 failures trip circuit breaker (threshold=2)
        registry.recordBlock(50L, 1L, "outage-ban-1", FIXED_INSTANT);
        registry.recordBlock(51L, 1L, "outage-ban-2", FIXED_INSTANT);

        assertThat(circuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(registry.isBlockedLocally(50L)).isTrue();
        assertThat(registry.isBlockedLocally(51L)).isTrue();

        // 3rd block while circuit breaker is OPEN must short-circuit Redis yet still enforce locally
        registry.recordBlock(52L, 1L, "outage-ban-3", FIXED_INSTANT);
        assertThat(registry.isBlockedLocally(52L)).isTrue();
        verify(stringRedisTemplate, times(2)).execute(any(RedisScript.class), anyList(), any(), any(), any());

        // refreshFromRedis while circuit breaker is OPEN short-circuits and returns local state
        Optional<BanState> state = registry.refreshFromRedis(52L);
        assertThat(state).isPresent();
        assertThat(state.get().blocked()).isTrue();
        verify(valueOperations, never()).get(any());
    }

    @Test
    void refreshesRemoteBanStateFromRedisAndIgnoresCorruptPayload() throws Exception {
        BanState remoteState = new BanState(77L, true, 4L, "remote-node-ban", FIXED_INSTANT);
        when(valueOperations.get("cl:ban:campaign:77"))
                .thenReturn(jsonMapper.writeValueAsString(remoteState));

        Optional<BanState> synced = registry.refreshFromRedis(77L);
        assertThat(synced).isPresent();
        assertThat(synced.get().blocked()).isTrue();
        assertThat(synced.get().banVersion()).isEqualTo(4L);
        assertThat(registry.isBlockedLocally(77L)).isTrue();

        when(valueOperations.get("cl:ban:campaign:78")).thenReturn("{not-valid-json");
        assertThat(registry.refreshFromRedis(78L)).isEmpty();
        assertThat(circuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void startupSyncPopulatesLocalAndRedisFromBlockedCampaignsAndRespectsToggle() {
        Campaign blocked1 = new Campaign();
        blocked1.setId(101L);
        blocked1.setStatus("BLOCKED");
        blocked1.setBanVersion(3L);
        blocked1.setBlockReason("phishing");
        blocked1.setBlockedAt(LocalDateTime.of(2026, 6, 15, 11, 30, 0));

        Campaign blocked2 = new Campaign();
        blocked2.setId(102L);
        blocked2.setStatus("BLOCKED");
        blocked2.setBanVersion(1L);
        blocked2.setBlockReason("spam");

        when(campaignMapper.findBlockedCampaigns()).thenReturn(List.of(blocked1, blocked2));
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(1L);

        CampaignBanSyncRunner runner = new CampaignBanSyncRunner(
                campaignMapper,
                registry,
                RiskControlProperties.defaults()
        );
        runner.run(new DefaultApplicationArguments());

        assertThat(registry.isBlockedLocally(101L)).isTrue();
        assertThat(registry.currentBanVersion(101L)).isEqualTo(3L);
        assertThat(registry.isBlockedLocally(102L)).isTrue();
        assertThat(registry.activeBlockedCount()).isEqualTo(2);
        verify(stringRedisTemplate, times(2)).execute(any(RedisScript.class), anyList(), any(), any(), any());

        // Disabled toggle makes zero DB/Redis calls
        CampaignMapper untouchedMapper = org.mockito.Mockito.mock(CampaignMapper.class);
        CampaignBanSyncRunner disabledRunner = new CampaignBanSyncRunner(
                untouchedMapper,
                registry,
                new RiskControlProperties(false, RiskControlProperties.DEFAULT_REDIS_KEY_PREFIX)
        );
        disabledRunner.run(new DefaultApplicationArguments());
        verifyNoInteractions(untouchedMapper);
    }

    @Test
    void shortCodeFastIndexRespectsActiveBanStateAndClearsAfterUnblock() {
        registry.applyLocalState(new BanState(88L, true, 1L, "fast-block", FIXED_INSTANT));
        registry.registerBlockedShortCodes(88L, List.of("Fast0001", "Fast0002"));

        assertThat(registry.findBlockedStateByShortCode("Fast0001"))
                .isPresent()
                .get()
                .extracting(BanState::campaignId, BanState::banVersion, BanState::reason)
                .containsExactly(88L, 1L, "fast-block");

        // Unblocking at v2 immediately invalidates fast index lookup even before explicit clear
        registry.applyLocalState(new BanState(88L, false, 2L, null, FIXED_INSTANT.plusSeconds(5)));
        assertThat(registry.findBlockedStateByShortCode("Fast0001")).isEmpty();

        registry.clearBlockedShortCodes(List.of("Fast0001", "Fast0002"));
        assertThat(registry.findBlockedStateByShortCode("Fast0002")).isEmpty();
    }

    @Test
    void rechecksLocallyBlockedCampaignAfterIntervalAndConvergesRemoteUnblock() throws Exception {
        MutableClock mutableClock = new MutableClock(FIXED_INSTANT, ZoneId.of("Asia/Shanghai"));
        DefaultCampaignBanRegistry timedRegistry = new DefaultCampaignBanRegistry(
                stringRedisTemplate,
                jsonMapper,
                circuitBreaker,
                new RiskControlProperties(true, RiskControlProperties.DEFAULT_REDIS_KEY_PREFIX, new RiskControlProperties.Ban(5_000L, 100_000L)),
                new SimpleMeterRegistry(),
                mutableClock
        );

        timedRegistry.applyLocalState(new BanState(201L, true, 1L, "peer-ban", mutableClock.instant()));
        timedRegistry.registerBlockedShortCodes(201L, List.of("Peer0001", "Peer0002"));

        // Within recheck interval (4999ms < 5000ms): hot path stays O(1) with zero Redis calls
        mutableClock.advanceMillis(4_999L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Peer0001")).isPresent();
        assertThat(timedRegistry.isBlockedLocally(201L)).isTrue();
        verify(valueOperations, never()).get(any());

        // Remote peer unblocks at banVersion=2 in Redis
        BanState remoteUnblocked = new BanState(201L, false, 2L, null, mutableClock.instant());
        when(valueOperations.get("cl:ban:campaign:201"))
                .thenReturn(jsonMapper.writeValueAsString(remoteUnblocked));

        // At 5000ms boundary: recheck fires once, converges local state, and clears all campaign short codes
        mutableClock.advanceMillis(1L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Peer0001")).isEmpty();
        assertThat(timedRegistry.isBlockedLocally(201L)).isFalse();
        assertThat(timedRegistry.currentBanVersion(201L)).isEqualTo(2L);
        assertThat(timedRegistry.blockedShortCodeIndexSize()).isZero();
        assertThat(timedRegistry.findBlockedStateByShortCode("Peer0002")).isEmpty();
        verify(valueOperations, times(1)).get("cl:ban:campaign:201");
    }

    @Test
    void coalescesConcurrentRechecksAndRetainsFailSafeBlockWithoutHammeringRedisOnOutage() throws Exception {
        MutableClock mutableClock = new MutableClock(FIXED_INSTANT, ZoneId.of("Asia/Shanghai"));
        RedisCircuitBreaker localBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(30), 1),
                new SimpleMeterRegistry()
        );
        DefaultCampaignBanRegistry timedRegistry = new DefaultCampaignBanRegistry(
                stringRedisTemplate,
                jsonMapper,
                localBreaker,
                new RiskControlProperties(true, RiskControlProperties.DEFAULT_REDIS_KEY_PREFIX, new RiskControlProperties.Ban(5_000L, 100_000L)),
                new SimpleMeterRegistry(),
                mutableClock
        );

        // Part 1: Coalesce concurrent rechecks so only 1 thread queries Redis per interval
        timedRegistry.applyLocalState(new BanState(202L, true, 1L, "coalesce-ban", mutableClock.instant()));
        timedRegistry.registerBlockedShortCodes(202L, List.of("Coal0001"));
        mutableClock.advanceMillis(5_000L);

        CountDownLatch redisEntered = new CountDownLatch(1);
        CountDownLatch allowRedisReturn = new CountDownLatch(1);
        AtomicInteger redisCalls = new AtomicInteger();
        BanState remoteUnblocked = new BanState(202L, false, 2L, null, mutableClock.instant());
        String unblockedPayload = jsonMapper.writeValueAsString(remoteUnblocked);

        when(valueOperations.get("cl:ban:campaign:202")).thenAnswer(invocation -> {
            redisCalls.incrementAndGet();
            redisEntered.countDown();
            assertThat(allowRedisReturn.await(5, TimeUnit.SECONDS)).isTrue();
            return unblockedPayload;
        });

        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            Future<Optional<BanState>> leaderFuture = pool.submit(() -> timedRegistry.findBlockedStateByShortCode("Coal0001"));
            assertThat(redisEntered.await(5, TimeUnit.SECONDS)).isTrue();

            List<Future<Optional<BanState>>> followerFutures = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                followerFutures.add(pool.submit(() -> timedRegistry.findBlockedStateByShortCode("Coal0001")));
            }
            for (Future<Optional<BanState>> follower : followerFutures) {
                // Followers do not block on Redis and retain fail-safe BLOCKED while leader is in flight
                assertThat(follower.get(5, TimeUnit.SECONDS)).isPresent();
            }

            allowRedisReturn.countDown();
            assertThat(leaderFuture.get(5, TimeUnit.SECONDS)).isEmpty();
            assertThat(redisCalls.get()).isEqualTo(1);
            assertThat(timedRegistry.isBlockedLocally(202L)).isFalse();
            assertThat(timedRegistry.findBlockedStateByShortCode("Coal0001")).isEmpty();
        } finally {
            pool.shutdownNow();
        }

        // Part 2: Redis failure & circuit-open retain fail-safe BLOCKED and bump next-check timestamp
        timedRegistry.applyLocalState(new BanState(203L, true, 1L, "outage-ban", mutableClock.instant()));
        timedRegistry.registerBlockedShortCodes(203L, List.of("Fail0001"));
        when(valueOperations.get("cl:ban:campaign:203"))
                .thenThrow(new RedisConnectionFailureException("redis unreachable"));

        mutableClock.advanceMillis(5_000L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Fail0001")).isPresent();
        // Repeated checks within next interval must NOT hammer Redis
        mutableClock.advanceMillis(4_999L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Fail0001")).isPresent();
        assertThat(timedRegistry.isBlockedLocally(203L)).isTrue();
        verify(valueOperations, times(1)).get("cl:ban:campaign:203");

        // Second interval trips circuit breaker (threshold=2) while keeping fail-safe BLOCKED
        mutableClock.advanceMillis(1L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Fail0001")).isPresent();
        assertThat(localBreaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        verify(valueOperations, times(2)).get("cl:ban:campaign:203");

        // Third interval while circuit breaker is OPEN short-circuits without touching Redis
        mutableClock.advanceMillis(5_000L);
        assertThat(timedRegistry.findBlockedStateByShortCode("Fail0001")).isPresent();
        verify(valueOperations, times(2)).get("cl:ban:campaign:203");
    }

    @Test
    @SuppressWarnings("unchecked")
    void healsStaleRedisBanKeyWhenObserveSnapshotSeesNewerVersionAndFailsOpenOnRedisError() {
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("cl:ban:campaign:301")), eq("2"), eq("0"), any(String.class)))
                .thenReturn(1L);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("cl:ban:campaign:302")), eq("2"), eq("0"), any(String.class)))
                .thenReturn(1L);
        when(stringRedisTemplate.execute(any(RedisScript.class), eq(List.of("cl:ban:campaign:304")), eq("2"), eq("0"), any(String.class)))
                .thenThrow(new RedisConnectionFailureException("redis down during heal"));

        // Warm node holding stale local BLOCKED v1 observes newer ACTIVE v2 -> advances local, clears index, heals Redis
        registry.applyLocalState(new BanState(301L, true, 1L, "stale-outage-ban", FIXED_INSTANT));
        registry.registerBlockedShortCodes(301L, List.of("Heal0001"));
        registry.observeSnapshot(301L, "ACTIVE", 2L);

        assertThat(registry.isBlockedLocally(301L)).isFalse();
        assertThat(registry.currentBanVersion(301L)).isEqualTo(2L);
        assertThat(registry.blockedShortCodeIndexSize()).isZero();
        verify(stringRedisTemplate, times(1)).execute(
                any(RedisScript.class), eq(List.of("cl:ban:campaign:301")), eq("2"), eq("0"), any(String.class)
        );

        // Observing the same version again must NOT trigger redundant Redis writes
        registry.observeSnapshot(301L, "ACTIVE", 2L);
        verify(stringRedisTemplate, times(1)).execute(
                any(RedisScript.class), eq(List.of("cl:ban:campaign:301")), eq("2"), eq("0"), any(String.class)
        );

        // Cold node observing ACTIVE v2 (> 0) also records local v2 and heals stale Redis key
        registry.observeSnapshot(302L, "ACTIVE", 2L);
        assertThat(registry.isBlockedLocally(302L)).isFalse();
        assertThat(registry.currentBanVersion(302L)).isEqualTo(2L);
        verify(stringRedisTemplate, times(1)).execute(
                any(RedisScript.class), eq(List.of("cl:ban:campaign:302")), eq("2"), eq("0"), any(String.class)
        );

        // Normal never-banned campaign (ACTIVE v0) causes zero local tracking and zero Redis writes
        registry.observeSnapshot(303L, "ACTIVE", 0L);
        assertThat(registry.localState(303L)).isEmpty();
        verify(stringRedisTemplate, never()).execute(
                any(RedisScript.class), eq(List.of("cl:ban:campaign:303")), any(), any(), any()
        );

        // Redis failure during heal is fail-open and still advances local state monotonically
        registry.applyLocalState(new BanState(304L, true, 1L, "ban", FIXED_INSTANT));
        registry.observeSnapshot(304L, "ACTIVE", 2L);
        assertThat(registry.isBlockedLocally(304L)).isFalse();
        assertThat(registry.currentBanVersion(304L)).isEqualTo(2L);
    }

    @Test
    void isBlockedHonorsNewerSnapshotVersionAndAdvancesLocalStateMonotonically() {
        registry.applyLocalState(new BanState(401L, true, 1L, "local-stale-ban", FIXED_INSTANT));
        registry.registerBlockedShortCodes(401L, List.of("Ver00001"));

        // Strictly newer ACTIVE snapshot (v2 > v1) must NOT be overridden by stale local.blocked()
        assertThat(registry.isBlocked(401L, "ACTIVE", 2L)).isFalse();
        assertThat(registry.isBlockedLocally(401L)).isFalse();
        assertThat(registry.currentBanVersion(401L)).isEqualTo(2L);
        assertThat(registry.blockedShortCodeIndexSize()).isZero();

        // Older BLOCKED snapshot (v1 < v2) remains rejected
        assertThat(registry.isBlocked(401L, "BLOCKED", 1L)).isFalse();

        // Newer BLOCKED snapshot (v3 > v2) advances local state back to BLOCKED
        assertThat(registry.isBlocked(401L, "BLOCKED", 3L)).isTrue();
        assertThat(registry.isBlockedLocally(401L)).isTrue();
        assertThat(registry.currentBanVersion(401L)).isEqualTo(3L);
    }

    @Test
    void boundsShortCodeIndexAndValidatesRiskControlProperties() {
        DefaultCampaignBanRegistry boundedRegistry = new DefaultCampaignBanRegistry(
                stringRedisTemplate,
                jsonMapper,
                circuitBreaker,
                new RiskControlProperties(true, RiskControlProperties.DEFAULT_REDIS_KEY_PREFIX, new RiskControlProperties.Ban(5_000L, 3L)),
                new SimpleMeterRegistry(),
                FIXED_CLOCK
        );

        boundedRegistry.applyLocalState(new BanState(501L, true, 1L, "bounded-test", FIXED_INSTANT));
        boundedRegistry.registerBlockedShortCodes(
                501L,
                List.of("Cap00001", "Cap00002", "Cap00003", "Cap00004", "Cap00005", "Cap00006")
        );
        assertThat(boundedRegistry.blockedShortCodeIndexSize()).isLessThanOrEqualTo(3L);

        boundedRegistry.applyLocalState(new BanState(501L, false, 2L, null, FIXED_INSTANT.plusSeconds(5)));
        assertThat(boundedRegistry.blockedShortCodeIndexSize()).isZero();

        assertThat(RiskControlProperties.defaults().localRecheckIntervalMs()).isEqualTo(5_000L);
        assertThat(RiskControlProperties.defaults().shortCodeIndexMaxSize()).isEqualTo(100_000L);
        assertThatThrownBy(() -> new RiskControlProperties.Ban(-1L, 100L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RiskControlProperties.Ban(5_000L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private double staleRejectedCount() {
        return meterRegistry.get(DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC).counter().count();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        private MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void advanceMillis(long millis) {
            current.updateAndGet(instant -> instant.plusMillis(millis));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current.get(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
