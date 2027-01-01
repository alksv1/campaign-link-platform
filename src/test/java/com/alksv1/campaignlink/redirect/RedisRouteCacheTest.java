package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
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
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RedisRouteCacheTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC);

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    private ObjectMapper objectMapper;
    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                FIXED_CLOCK
        );
    }

    @Test
    void bypassesRedisCompletelyWhenDisabled() {
        L2RouteCacheProperties disabledProps = new L2RouteCacheProperties(false, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, disabledProps, circuitBreaker, meterRegistry);

        RouteSnapshot snapshot = sampleSnapshot("AbCd1234", LocalDateTime.of(2026, 6, 1, 0, 0, 0), LocalDateTime.of(2026, 6, 30, 23, 59, 59));
        assertThat(cache.isEnabled()).isFalse();
        assertThat(cache.get("AbCd1234")).isEmpty();
        assertThat(cache.currentInvalidationVersion("AbCd1234")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        cache.put(snapshot);
        assertThat(cache.putIfUnchanged(snapshot, 0L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234", "EfGh5678"));

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("bypass")).isEqualTo(1.0);
        assertThat(evictRequestCount("bypass")).isEqualTo(2.0);
        assertThat(backfillSkippedCount()).isZero();
    }

    @Test
    void serializesPureJsonWithDateTimeAndDeserializesOnHitUsingHashTagKeys() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        LocalDateTime startAt = LocalDateTime.of(2026, 6, 15, 9, 30, 45);
        LocalDateTime endAt = LocalDateTime.of(2026, 6, 20, 23, 59, 59);
        RouteSnapshot original = sampleSnapshot("AbCd1234", startAt, endAt);

        cache.put(original);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations).set(eq("cl:route:{AbCd1234}"), payloadCaptor.capture(), ttlCaptor.capture());

        String storedJson = payloadCaptor.getValue();
        assertThat(storedJson)
                .doesNotContain("@class")
                .contains("\"shortCode\":\"AbCd1234\"")
                .contains("2026-06-15T09:30:45");
        assertThat(ttlCaptor.getValue())
                .isGreaterThanOrEqualTo(Duration.ofSeconds(300))
                .isLessThanOrEqualTo(Duration.ofSeconds(360));

        when(valueOperations.get("cl:route:{AbCd1234}")).thenReturn(storedJson);
        assertThat(cache.get("AbCd1234")).contains(original);
        assertThat(requestCount("hit")).isEqualTo(1.0);
    }

    @Test
    void handlesMissBlankInputsAndTtlJitterCleanly() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:{Miss0001}")).thenReturn(null);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.get(null)).isEmpty();
        assertThat(cache.get("   ")).isEmpty();
        cache.put(null);
        cache.put(sampleSnapshot("   ", null, null));
        cache.evict(null);
        cache.evict("   ");
        assertThat(cache.get("Miss0001")).isEmpty();
        assertThat(requestCount("miss")).isEqualTo(1.0);

        RouteSnapshot snapshot = sampleSnapshot("Jit00001", null, null);
        Set<Long> observedSeconds = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            cache.put(snapshot);
        }
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations, times(100)).set(eq("cl:route:{Jit00001}"), any(String.class), ttlCaptor.capture());
        for (Duration ttl : ttlCaptor.getAllValues()) {
            assertThat(ttl.toSeconds()).isBetween(300L, 360L);
            observedSeconds.add(ttl.toSeconds());
        }
        assertThat(observedSeconds.size()).isGreaterThan(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{not-valid-json",
            "null",
            "{}",
            "{\"shortCode\":\"BadJson1\"}",
            "{\"shortCode\":\"Other999\",\"targetUrl\":\"https://example.com\",\"status\":\"ACTIVE\",\"bizType\":\"MARKETING\",\"bizId\":\"10\"}"
    })
    void degradesGracefullyOnCorruptIncompleteOrMismatchedJsonWithoutTrippingCircuitBreaker(String badPayload) {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:{BadJson1}")).thenReturn(badPayload);
        RedisCircuitBreaker strictBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                FIXED_CLOCK
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, strictBreaker, meterRegistry);

        strictBreaker.tryAcquirePermission();
        strictBreaker.onFailure();
        assertThat(cache.get("BadJson1")).isEmpty();
        assertThat(strictBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(requestCount("error")).isEqualTo(1.0);
    }

    @Test
    void readsCurrentInvalidationVersionAndFailsOpenOnCorruptOrRedisErrors() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:inv:{Absent01}")).thenReturn(null);
        when(valueOperations.get("cl:route:inv:{Ver00001}")).thenReturn("7");
        when(valueOperations.get("cl:route:inv:{BadVer01}")).thenReturn("corrupt");
        when(valueOperations.get("cl:route:inv:{NegVer01}")).thenReturn("-3");
        when(valueOperations.get("cl:route:inv:{ErrVer01}"))
                .thenThrow(new RedisConnectionFailureException("inv read fail"));

        RedisCircuitBreaker strictBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                FIXED_CLOCK
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, strictBreaker, meterRegistry);

        assertThat(cache.currentInvalidationVersion(null)).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(cache.currentInvalidationVersion("   ")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(cache.currentInvalidationVersion("Absent01")).isZero();
        assertThat(cache.currentInvalidationVersion("Ver00001")).isEqualTo(7L);
        assertThat(cache.currentInvalidationVersion("BadVer01")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(cache.currentInvalidationVersion("NegVer01")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(strictBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        assertThat(cache.currentInvalidationVersion("ErrVer01")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThat(strictBreaker.isOpen()).isTrue();
        assertThat(cache.currentInvalidationVersion("Absent01")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void putsConditionallyWithCoLocatedHashTagLuaScriptAndRecordsSkippedBackfills() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);
        RouteSnapshot snapshot = sampleSnapshot("Put00001", null, null);

        assertThat(cache.putIfUnchanged(null, 0L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        assertThat(cache.putIfUnchanged(sampleSnapshot("   ", null, null), 0L))
                .isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        assertThat(cache.putIfUnchanged(snapshot, RedisRouteCache.INVALIDATION_VERSION_UNKNOWN))
                .isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        verifyNoInteractions(stringRedisTemplate);

        when(stringRedisTemplate.execute(
                any(RedisScript.class),
                eq(List.of("cl:route:{Put00001}", "cl:route:inv:{Put00001}")),
                anyString(),
                anyString(),
                eq("2")
        )).thenReturn(1L, 0L, null).thenThrow(new RedisConnectionFailureException("lua write fail"));

        assertThat(cache.putIfUnchanged(snapshot, 2L)).isEqualTo(RedisRouteCache.BackfillStatus.WRITTEN);
        assertThat(cache.putIfUnchanged(snapshot, 2L)).isEqualTo(RedisRouteCache.BackfillStatus.SKIPPED_STALE);
        assertThat(cache.putIfUnchanged(snapshot, 2L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        assertThat(cache.putIfUnchanged(snapshot, 2L)).isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);

        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> ttlCaptor = ArgumentCaptor.forClass(String.class);
        verify(stringRedisTemplate, times(4)).execute(
                scriptCaptor.capture(),
                eq(List.of("cl:route:{Put00001}", "cl:route:inv:{Put00001}")),
                payloadCaptor.capture(),
                ttlCaptor.capture(),
                eq("2")
        );
        assertThat(scriptCaptor.getAllValues().getFirst().getScriptAsString())
                .contains("KEYS[2]")
                .contains("ARGV[3]")
                .contains("SET");
        assertThat(payloadCaptor.getAllValues().getFirst()).contains("\"shortCode\":\"Put00001\"");
        assertThat(Long.parseLong(ttlCaptor.getAllValues().getFirst())).isBetween(300L, 360L);
        assertThat(backfillSkippedCount()).isEqualTo(1.0);
        assertThat(writeFailedCount()).isEqualTo(2.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void evictsSingleAndCollectionKeysAtomicallyPerShortCodeWithClusterHashTags() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 500, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), anyString())).thenReturn(1L);

        cache.evict("AbCd1234");
        ArgumentCaptor<RedisScript<Long>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(
                scriptCaptor.capture(),
                eq(List.of("cl:route:{AbCd1234}", "cl:route:inv:{AbCd1234}")),
                eq("1000")
        );
        assertThat(scriptCaptor.getValue().getScriptAsString())
                .contains("DEL")
                .contains("INCR")
                .contains("EXPIRE");
        assertThat(evictRequestCount("success")).isEqualTo(1.0);

        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));

        cache.evictAll(Arrays.asList("Code0001", null, "Code0001", "   ", "Code0002"));
        verify(stringRedisTemplate).execute(
                any(RedisScript.class),
                eq(List.of("cl:route:{Code0001}", "cl:route:inv:{Code0001}")),
                eq("1000")
        );
        verify(stringRedisTemplate).execute(
                any(RedisScript.class),
                eq(List.of("cl:route:{Code0002}", "cl:route:inv:{Code0002}")),
                eq("1000")
        );
        assertThat(evictRequestCount("success")).isEqualTo(3.0);

        // Smaller TTL still enforces minimum 600s invalidation counter TTL
        L2RouteCacheProperties shortTtlProps = new L2RouteCacheProperties(true, "cl:route:", 120, 30);
        RedisRouteCache shortTtlCache = new RedisRouteCache(
                stringRedisTemplate, objectMapper, shortTtlProps, circuitBreaker, new SimpleMeterRegistry()
        );
        shortTtlCache.evict("MinTtl01");
        verify(stringRedisTemplate).execute(
                any(RedisScript.class),
                eq(List.of("cl:route:{MinTtl01}", "cl:route:inv:{MinTtl01}")),
                eq("600")
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void degradesGracefullyOnRedisFailuresAndShortCircuitsWhenCircuitBreakerOpens() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:{Trip0001}"))
                .thenThrow(new RedisConnectionFailureException("Redis timeout"));

        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                FIXED_CLOCK
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, breaker, meterRegistry);

        assertThat(cache.get("Trip0001")).isEmpty();
        assertThat(cache.get("Trip0001")).isEmpty();
        assertThat(breaker.isOpen()).isTrue();

        // Circuit OPEN: get, currentInvalidationVersion, put, putIfUnchanged, evict, evictAll all short-circuit
        assertThat(cache.get("Trip0001")).isEmpty();
        assertThat(cache.currentInvalidationVersion("Trip0001")).isEqualTo(RedisRouteCache.INVALIDATION_VERSION_UNKNOWN);
        assertThatCode(() -> cache.put(sampleSnapshot("Trip0001", null, null))).doesNotThrowAnyException();
        assertThat(cache.putIfUnchanged(sampleSnapshot("Trip0001", null, null), 0L))
                .isEqualTo(RedisRouteCache.BackfillStatus.BYPASSED);
        assertThatCode(() -> cache.evict("Trip0001")).doesNotThrowAnyException();
        assertThatCode(() -> cache.evictAll(List.of("Trip0001", "Trip0002"))).doesNotThrowAnyException();

        verify(valueOperations, times(2)).get("cl:route:{Trip0001}");
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), anyList(), anyString());
        assertThat(requestCount("error")).isEqualTo(2.0);
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
        assertThat(evictRequestCount("circuit_open")).isEqualTo(2.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void degradesGracefullyOnWriteAndEvictErrorsAndStopsEvictAllWhenCircuitOpens() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RedisConnectionFailureException("write fail"))
                .when(valueOperations).set(eq("cl:route:{ErrWrt01}"), any(String.class), any(Duration.class));
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), anyString()))
                .thenThrow(new RedisConnectionFailureException("evict lua fail"));

        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 3, Duration.ofSeconds(10), 1),
                meterRegistry,
                FIXED_CLOCK
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, breaker, meterRegistry);

        assertThatCode(() -> cache.put(sampleSnapshot("ErrWrt01", null, null))).doesNotThrowAnyException();
        assertThatCode(() -> cache.evict("ErrDel01")).doesNotThrowAnyException();
        // 3rd failure trips circuit breaker; 2nd item in evictAll short-circuits cleanly
        assertThatCode(() -> cache.evictAll(List.of("ErrBatch1", "ErrBatch2"))).doesNotThrowAnyException();

        assertThat(writeFailedCount()).isEqualTo(1.0);
        assertThat(evictFailedCount()).isEqualTo(2.0);
        assertThat(evictRequestCount("error")).isEqualTo(2.0);
        assertThat(evictRequestCount("circuit_open")).isEqualTo(1.0);
    }

    @Test
    void rejectsInvalidCacheProperties() {
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "  ", 300, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "cl:route:", 0, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "cl:route:", 300, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private double requestCount(String result) {
        return meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double writeFailedCount() {
        return meterRegistry.get(RedisRouteCache.WRITE_FAILED_METRIC).counter().count();
    }

    private double backfillSkippedCount() {
        return meterRegistry.get(RedisRouteCache.BACKFILL_SKIPPED_METRIC).counter().count();
    }

    private double evictRequestCount(String result) {
        return meterRegistry.get(RedisRouteCache.EVICT_REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double evictFailedCount() {
        return meterRegistry.get(RedisRouteCache.EVICT_FAILED_METRIC).counter().count();
    }

    private static RouteSnapshot sampleSnapshot(String shortCode, LocalDateTime startAt, LocalDateTime endAt) {
        return new RouteSnapshot(
                shortCode,
                "https://example.com/landing?utm_source=wechat",
                ShortLinkStatus.ACTIVE,
                null,
                startAt,
                endAt,
                "MARKETING",
                "10"
        );
    }
}
