package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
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
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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

        assertThat(cache.isEnabled()).isFalse();
        assertThat(cache.get("AbCd1234")).isEmpty();
        cache.put(sampleSnapshot("AbCd1234", LocalDateTime.of(2026, 6, 1, 0, 0, 0), LocalDateTime.of(2026, 6, 30, 23, 59, 59)));
        cache.evict("AbCd1234");
        cache.evictAll(List.of("AbCd1234", "EfGh5678"));

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("bypass")).isEqualTo(1.0);
        assertThat(evictRequestCount("bypass")).isEqualTo(2.0);
    }

    @Test
    void serializesPureJsonWithDateTimeAndDeserializesOnHit() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        LocalDateTime startAt = LocalDateTime.of(2026, 6, 15, 9, 30, 45);
        LocalDateTime endAt = LocalDateTime.of(2026, 6, 20, 23, 59, 59);
        RouteSnapshot original = sampleSnapshot("AbCd1234", startAt, endAt);

        cache.put(original);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations).set(eq("cl:route:AbCd1234"), payloadCaptor.capture(), ttlCaptor.capture());

        String storedJson = payloadCaptor.getValue();
        assertThat(storedJson)
                .doesNotContain("@class")
                .contains("\"shortCode\":\"AbCd1234\"")
                .contains("2026-06-15T09:30:45");
        assertThat(ttlCaptor.getValue())
                .isGreaterThanOrEqualTo(Duration.ofSeconds(300))
                .isLessThanOrEqualTo(Duration.ofSeconds(360));

        when(valueOperations.get("cl:route:AbCd1234")).thenReturn(storedJson);
        assertThat(cache.get("AbCd1234")).contains(original);
        assertThat(requestCount("hit")).isEqualTo(1.0);
    }

    @Test
    void handlesMissBlankInputsAndTtlJitterCleanly() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:Miss0001")).thenReturn(null);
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
        verify(valueOperations, times(100)).set(eq("cl:route:Jit00001"), any(String.class), ttlCaptor.capture());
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
            "{\"campaignId\":1,\"trackingLinkId\":2,\"shortCode\":\"Other999\",\"channel\":\"wechat\",\"targetUrl\":\"https://example.com\",\"linkStatus\":\"ACTIVE\",\"campaignStatus\":\"ACTIVE\"}"
    })
    void degradesGracefullyOnCorruptIncompleteOrMismatchedJsonWithoutTrippingCircuitBreaker(String badPayload) {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:BadJson1")).thenReturn(badPayload);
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
    void evictsSingleAndBatchedKeysWithSimpleRedisDel() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        cache.evict("AbCd1234");
        verify(stringRedisTemplate).delete("cl:route:AbCd1234");
        assertThat(evictRequestCount("success")).isEqualTo(1.0);

        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));

        List<String> shortCodes = new ArrayList<>();
        IntStream.rangeClosed(1, 1205).forEach(i -> shortCodes.add(String.format("Code%04d", i)));
        shortCodes.add("Code0001");
        cache.evictAll(shortCodes);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> batchCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(stringRedisTemplate, times(3)).delete(batchCaptor.capture());
        List<Collection<String>> batches = batchCaptor.getAllValues();
        assertThat(batches.get(0)).hasSize(RedisRouteCache.EVICT_BATCH_SIZE);
        assertThat(batches.get(1)).hasSize(RedisRouteCache.EVICT_BATCH_SIZE);
        assertThat(batches.get(2)).hasSize(205);
        assertThat(evictRequestCount("success")).isEqualTo(4.0);
    }

    @Test
    void degradesGracefullyOnRedisFailuresAndShortCircuitsWhenCircuitBreakerOpens() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:Trip0001"))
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

        // Circuit OPEN: get, put, evict, evictAll all short-circuit without touching Redis
        assertThat(cache.get("Trip0001")).isEmpty();
        assertThatCode(() -> cache.put(sampleSnapshot("Trip0001", null, null))).doesNotThrowAnyException();
        assertThatCode(() -> cache.evict("Trip0001")).doesNotThrowAnyException();
        assertThatCode(() -> cache.evictAll(List.of("Trip0001", "Trip0002"))).doesNotThrowAnyException();

        verify(valueOperations, times(2)).get("cl:route:Trip0001");
        assertThat(requestCount("error")).isEqualTo(2.0);
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
        assertThat(evictRequestCount("circuit_open")).isEqualTo(2.0);
    }

    @Test
    void degradesGracefullyOnWriteSerializationAndEvictErrors() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RedisConnectionFailureException("write fail"))
                .when(valueOperations).set(eq("cl:route:ErrWrt01"), any(String.class), any(Duration.class));
        when(stringRedisTemplate.delete("cl:route:ErrDel01"))
                .thenThrow(new RedisConnectionFailureException("del fail"));
        when(stringRedisTemplate.delete(anyCollection()))
                .thenThrow(new RedisConnectionFailureException("batch del fail"));

        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThatCode(() -> cache.put(sampleSnapshot("ErrWrt01", null, null))).doesNotThrowAnyException();
        assertThatCode(() -> cache.evict("ErrDel01")).doesNotThrowAnyException();
        assertThatCode(() -> cache.evictAll(List.of("ErrBatch1", "ErrBatch2"))).doesNotThrowAnyException();

        assertThat(writeFailedCount()).isEqualTo(1.0);
        assertThat(evictFailedCount()).isEqualTo(2.0);
        assertThat(evictRequestCount("error")).isEqualTo(2.0);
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
                10L, 20L, shortCode, "wechat",
                "https://example.com/landing?utm_source=wechat",
                "ACTIVE", "ACTIVE", startAt, endAt
        );
    }
}
