package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisRouteCacheTest {

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOps;

    private ObjectMapper objectMapper;
    private SimpleMeterRegistry registry;
    private RedisCircuitBreaker circuitBreaker;
    private RedisRouteCache cache;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        registry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 3, Duration.ofSeconds(10), 1),
                registry,
                Clock.fixed(Instant.parse("2026-06-15T10:00:00Z"), ZoneOffset.UTC)
        );
        cache = new RedisRouteCache(
                redisTemplate,
                objectMapper,
                new L2RouteCacheProperties(true, "sl:route:", 300, 60),
                circuitBreaker,
                registry
        );
    }

    @Test
    void readsWritesAndHandlesCorruptOrMismatchedSnapshots() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        RouteSnapshot snap = snapshot("AbCd1234", "https://example.com/1");
        String json = objectMapper.writeValueAsString(snap);

        when(valueOps.get("sl:route:{AbCd1234}")).thenReturn(json);
        assertThat(cache.get("AbCd1234")).contains(snap);

        when(valueOps.get("sl:route:{Miss0001}")).thenReturn(null);
        assertThat(cache.get("Miss0001")).isEmpty();

        // Corrupt JSON -> fail-open empty
        when(valueOps.get("sl:route:{BadJson1}")).thenReturn("{broken");
        assertThat(cache.get("BadJson1")).isEmpty();

        // Mismatched shortCode -> fail-open empty
        when(valueOps.get("sl:route:{Other001}")).thenReturn(json);
        assertThat(cache.get("Other001")).isEmpty();

        // Put writes with Hash-Tag key and jittered TTL
        cache.put(snap);
        verify(valueOps).set(eq("sl:route:{AbCd1234}"), anyString(), any(Duration.class));
        assertThat(cache.isEnabled()).isTrue();
    }

    @Test
    void handlesConditionalBackfillInvalidationVersionAndEvictAll() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        RouteSnapshot snap = snapshot("AbCd1234", "https://example.com/1");

        // Missing inv key -> version 0
        when(valueOps.get("sl:route:inv:{AbCd1234}")).thenReturn(null);
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isZero();

        when(valueOps.get("sl:route:inv:{AbCd1234}")).thenReturn("7");
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isEqualTo(7L);

        when(valueOps.get("sl:route:inv:{AbCd1234}")).thenReturn("-1");
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);

        when(valueOps.get("sl:route:inv:{AbCd1234}")).thenReturn("NaN");
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);

        // putIfUnchanged written / skipped / unexpected / bypassed
        when(redisTemplate.execute(eq(RedisRouteCache.PUT_IF_UNCHANGED_SCRIPT), eq(List.of("sl:route:{AbCd1234}", "sl:route:inv:{AbCd1234}")),
                anyString(), anyString(), eq("7"))).thenReturn(1L);
        assertThat(cache.putIfUnchanged(snap, 7L)).isEqualTo(RedisRouteCache.BackfillStatus.WRITTEN);

        when(redisTemplate.execute(eq(RedisRouteCache.PUT_IF_UNCHANGED_SCRIPT), anyList(), anyString(), anyString(), eq("7")))
                .thenReturn(0L);
        assertThat(cache.putIfUnchanged(snap, 7L)).isEqualTo(RedisRouteCache.BackfillStatus.SKIPPED_STALE);

        when(redisTemplate.execute(eq(RedisRouteCache.PUT_IF_UNCHANGED_SCRIPT), anyList(), anyString(), anyString(), eq("7")))
                .thenReturn(99L);
        assertThat(cache.putIfUnchanged(snap, 7L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);

        assertThat(cache.putIfUnchanged(snap, -1L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);

        // Evict & EvictAll
        when(redisTemplate.execute(eq(RedisRouteCache.EVICT_SCRIPT), anyList(), anyString())).thenReturn(1L);
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234", "EfGh5678", "AbCd1234"));
        assertThat(registry.get(RedisRouteCache.EVICT_REQUESTS_METRIC).tag("result", "success").counter().count())
                .isEqualTo(3.0);
    }

    @Test
    void opensCircuitBreakerOnRepeatedRedisFailuresAndBypassesWhenDisabled() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));

        for (int i = 0; i < 3; i++) {
            assertThat(cache.get("AbCd1234")).isEmpty();
        }
        assertThat(circuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        // Short-circuited without calling Redis
        assertThat(cache.get("AbCd1234")).isEmpty();
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(cache.putIfUnchanged(snapshot("AbCd1234", "https://example.com"), 0L))
                .isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234"));

        RedisRouteCache disabled = new RedisRouteCache(
                redisTemplate, objectMapper, new L2RouteCacheProperties(false, "sl:route:", 300, 0), circuitBreaker, registry
        );
        assertThat(disabled.get("AbCd1234")).isEqualTo(Optional.empty());
        disabled.put(snapshot("AbCd1234", "https://example.com"));
        disabled.evict("AbCd1234");
        disabled.evictAll(List.of("AbCd1234"));
    }

    @Test
    void handlesRedisExceptionsAcrossPutConditionalPutEvictAndBatchEvict() {
        SimpleMeterRegistry localReg = new SimpleMeterRegistry();
        RedisCircuitBreaker highThresholdCb = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 10, Duration.ofSeconds(10), 1),
                localReg,
                Clock.fixed(Instant.parse("2026-06-15T10:00:00Z"), ZoneOffset.UTC)
        );
        RedisRouteCache resilientCache = new RedisRouteCache(
                redisTemplate,
                objectMapper,
                new L2RouteCacheProperties(true, "sl:route:", 300, 0),
                highThresholdCb,
                localReg
        );
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        RouteSnapshot snap = snapshot("Err00001", "https://example.com/err");

        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("set fail"))
                .when(valueOps).set(anyString(), anyString(), any(Duration.class));
        resilientCache.put(snap);

        when(redisTemplate.execute(eq(RedisRouteCache.PUT_IF_UNCHANGED_SCRIPT), anyList(), anyString(), anyString(), anyString()))
                .thenThrow(new RedisConnectionFailureException("lua put fail"));
        assertThat(resilientCache.putIfUnchanged(snap, 0L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);

        when(redisTemplate.execute(eq(RedisRouteCache.EVICT_SCRIPT), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("lua evict fail"));
        resilientCache.evict("Err00001");
        resilientCache.evictAll(List.of("Err00001", "Err00002"));

        assertThat(localReg.get(RedisRouteCache.WRITE_FAILED_METRIC).counter().count()).isEqualTo(2.0);
        assertThat(localReg.get(RedisRouteCache.EVICT_FAILED_METRIC).counter().count()).isEqualTo(3.0);
    }

    private static RouteSnapshot snapshot(String code, String url) {
        return new RouteSnapshot(
                code, url, ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, null, "default", "MARKETING", "camp-1"
        );
    }
}
