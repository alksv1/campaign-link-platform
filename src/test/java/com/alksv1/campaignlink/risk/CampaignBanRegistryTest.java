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
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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

    private double staleRejectedCount() {
        return meterRegistry.get(DefaultCampaignBanRegistry.STALE_VERSION_REJECTED_METRIC).counter().count();
    }
}
