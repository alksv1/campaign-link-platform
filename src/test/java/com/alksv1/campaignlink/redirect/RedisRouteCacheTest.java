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

import java.time.Duration;
import java.time.LocalDateTime;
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
                meterRegistry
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
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(requestCount("error")).isZero();
        assertThat(writeFailedCount()).isZero();
        assertThat(evictRequestCount("bypass")).isEqualTo(2.0);
        assertThat(evictRequestCount("success")).isZero();
        assertThat(evictRequestCount("error")).isZero();
        assertThat(evictFailedCount()).isZero();
    }

    @Test
    void serializesPureJsonWithDateTimeAndDeserializesOnHit() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.isEnabled()).isTrue();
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
                .contains("2026-06-15T09:30:45")
                .contains("2026-06-20T23:59:59");
        assertThat(ttlCaptor.getValue())
                .isGreaterThanOrEqualTo(Duration.ofSeconds(300))
                .isLessThanOrEqualTo(Duration.ofSeconds(360));

        when(valueOperations.get("cl:route:AbCd1234")).thenReturn(storedJson);

        Optional<RouteSnapshot> hit = cache.get("AbCd1234");
        assertThat(hit).contains(original);
        assertThat(requestCount("hit")).isEqualTo(1.0);
        assertThat(requestCount("miss")).isZero();
        assertThat(requestCount("error")).isZero();
    }

    @Test
    void roundTripsSnapshotWithNullTimeWindowFields() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 0);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        RouteSnapshot original = sampleSnapshot("NoWin001", null, null);
        cache.put(original);

        ArgumentCaptor<String> payloadCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq("cl:route:NoWin001"), payloadCaptor.capture(), eq(Duration.ofSeconds(300)));

        when(valueOperations.get("cl:route:NoWin001")).thenReturn(payloadCaptor.getValue());
        assertThat(cache.get("NoWin001")).contains(original);
        assertThat(requestCount("hit")).isEqualTo(1.0);
    }

    @Test
    void returnsEmptyAndIncrementsMissMetricWhenKeyIsAbsent() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:Miss0001")).thenReturn(null);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.get("Miss0001")).isEmpty();
        assertThat(requestCount("miss")).isEqualTo(1.0);
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("error")).isZero();
    }

    @Test
    void skipsRedisReadAndMetricsWhenGetReceivesNullOrBlankShortCode() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.get(null)).isEmpty();
        assertThat(cache.get("")).isEmpty();
        assertThat(cache.get("   ")).isEmpty();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("miss")).isZero();
        assertThat(requestCount("bypass")).isZero();
        assertThat(requestCount("error")).isZero();
    }

    @Test
    void skipsRedisWriteWhenPutReceivesNullOrBlankShortCode() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        cache.put(null);
        cache.put(sampleSnapshot(null, null, null));
        cache.put(sampleSnapshot("", null, null));
        cache.put(sampleSnapshot("   ", null, null));

        verifyNoInteractions(stringRedisTemplate);
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    void computesTtlWithinConfiguredJitterRangeAndSupportsZeroJitter() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        L2RouteCacheProperties jitterProps = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache jitterCache = new RedisRouteCache(stringRedisTemplate, objectMapper, jitterProps, circuitBreaker, meterRegistry);

        RouteSnapshot snapshot = sampleSnapshot("Jit00001", null, null);
        Set<Long> observedSeconds = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            jitterCache.put(snapshot);
        }

        ArgumentCaptor<Duration> ttlCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(valueOperations, org.mockito.Mockito.times(200))
                .set(eq("cl:route:Jit00001"), any(String.class), ttlCaptor.capture());

        for (Duration ttl : ttlCaptor.getAllValues()) {
            long seconds = ttl.toSeconds();
            assertThat(seconds).isBetween(300L, 360L);
            observedSeconds.add(seconds);
        }
        assertThat(observedSeconds.size()).isGreaterThan(1);

        L2RouteCacheProperties noJitterProps = new L2RouteCacheProperties(true, "cl:route:", 120, 0);
        SimpleMeterRegistry noJitterRegistry = new SimpleMeterRegistry();
        RedisCircuitBreaker noJitterBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                noJitterRegistry
        );
        RedisRouteCache noJitterCache = new RedisRouteCache(stringRedisTemplate, objectMapper, noJitterProps, noJitterBreaker, noJitterRegistry);
        noJitterCache.put(sampleSnapshot("Fix00001", null, null));
        verify(valueOperations).set(eq("cl:route:Fix00001"), any(String.class), eq(Duration.ofSeconds(120)));
    }

    @Test
    void degradesGracefullyWhenRedisReadThrowsException() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:ErrRead1"))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis outage"));
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.get("ErrRead1")).isEmpty();
        assertThat(requestCount("error")).isEqualTo(1.0);
        assertThat(requestCount("hit")).isZero();
        assertThat(requestCount("miss")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{not-valid-json",
            "null",
            "{}",
            "{\"shortCode\":\"BadJson1\"}",
            "{\"campaignId\":1,\"trackingLinkId\":2,\"shortCode\":\"Other999\",\"channel\":\"wechat\",\"targetUrl\":\"https://example.com\",\"linkStatus\":\"ACTIVE\",\"campaignStatus\":\"ACTIVE\"}"
    })
    void degradesGracefullyOnCorruptIncompleteOrMismatchedJson(String badPayload) {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:BadJson1")).thenReturn(badPayload);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThat(cache.get("BadJson1")).isEmpty();
        assertThat(requestCount("error")).isEqualTo(1.0);
        assertThat(requestCount("hit")).isZero();
    }

    @Test
    void degradesGracefullyWhenRedisWriteThrowsException() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RedisConnectionFailureException("Simulated Redis write failure"))
                .when(valueOperations).set(eq("cl:route:ErrWrt01"), any(String.class), any(Duration.class));
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThatCode(() -> cache.put(sampleSnapshot("ErrWrt01", null, null))).doesNotThrowAnyException();
        assertThat(writeFailedCount()).isEqualTo(1.0);
    }

    @Test
    void evictsSingleShortCodeAndRecordsSuccessMetric() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        cache.evict("AbCd1234");

        verify(stringRedisTemplate).delete("cl:route:AbCd1234");
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(evictRequestCount("bypass")).isZero();
        assertThat(evictRequestCount("error")).isZero();
        assertThat(evictFailedCount()).isZero();
    }

    @Test
    void skipsRedisDeleteWhenEvictReceivesNullOrBlankShortCode() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        cache.evict(null);
        cache.evict("");
        cache.evict("   ");

        verifyNoInteractions(stringRedisTemplate);
        assertThat(evictRequestCount("success")).isZero();
        assertThat(evictRequestCount("error")).isZero();
    }

    @Test
    void degradesGracefullyWhenSingleEvictThrowsException() {
        when(stringRedisTemplate.delete("cl:route:ErrDel01"))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis delete failure"));
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        assertThatCode(() -> cache.evict("ErrDel01")).doesNotThrowAnyException();

        assertThat(evictRequestCount("error")).isEqualTo(1.0);
        assertThat(evictFailedCount()).isEqualTo(1.0);
        assertThat(evictRequestCount("success")).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void evictAllDeduplicatesFiltersBlankValuesAndSkipsEmptyInput() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        cache.evictAll(null);
        cache.evictAll(List.of());
        cache.evictAll(Arrays.asList(null, "", "   "));
        verifyNoInteractions(stringRedisTemplate);

        cache.evictAll(Arrays.asList("Code0001", null, "Code0002", "  ", "Code0001", "", "Code0003"));

        ArgumentCaptor<Collection<String>> keysCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(stringRedisTemplate).delete(keysCaptor.capture());
        assertThat(keysCaptor.getValue())
                .containsExactly("cl:route:Code0001", "cl:route:Code0002", "cl:route:Code0003");
        assertThat(evictRequestCount("success")).isEqualTo(1.0);
        assertThat(evictFailedCount()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void evictAllSplitsLargeKeySetsIntoBatchesOfFiveHundred() {
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        List<String> shortCodes = new ArrayList<>();
        IntStream.rangeClosed(1, 1205).forEach(i -> shortCodes.add(String.format("Code%04d", i)));
        shortCodes.add("Code0001"); // duplicate should be deduplicated

        cache.evictAll(shortCodes);

        ArgumentCaptor<Collection<String>> batchCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(stringRedisTemplate, times(3)).delete(batchCaptor.capture());

        List<Collection<String>> batches = batchCaptor.getAllValues();
        assertThat(batches).hasSize(3);
        assertThat(batches.get(0)).hasSize(RedisRouteCache.EVICT_BATCH_SIZE);
        assertThat(batches.get(1)).hasSize(RedisRouteCache.EVICT_BATCH_SIZE);
        assertThat(batches.get(2)).hasSize(205);
        assertThat(batches.get(0)).first().isEqualTo("cl:route:Code0001");
        assertThat(batches.get(2)).last().isEqualTo("cl:route:Code1205");
        assertThat(evictRequestCount("success")).isEqualTo(3.0);
        assertThat(evictRequestCount("error")).isZero();
        assertThat(evictFailedCount()).isZero();
    }

    @Test
    void evictAllContinuesRemainingBatchesAndDoesNotThrowWhenOneBatchFails() {
        when(stringRedisTemplate.delete(anyCollection()))
                .thenReturn(500L)
                .thenThrow(new RedisConnectionFailureException("Simulated Redis timeout on batch 2"))
                .thenReturn(10L);
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, circuitBreaker, meterRegistry);

        List<String> shortCodes = IntStream.rangeClosed(1, 1010)
                .mapToObj(i -> String.format("Code%04d", i))
                .toList();

        assertThatCode(() -> cache.evictAll(shortCodes)).doesNotThrowAnyException();

        verify(stringRedisTemplate, times(3)).delete(anyCollection());
        assertThat(evictRequestCount("success")).isEqualTo(2.0);
        assertThat(evictRequestCount("error")).isEqualTo(1.0);
        assertThat(evictFailedCount()).isEqualTo(1.0);
    }

    @Test
    void rejectsInvalidCacheProperties() {
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "  ", 300, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "cl:route:", 0, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "cl:route:", -10, 60))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L2RouteCacheProperties(true, "cl:route:", 300, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shortCircuitsAllRedisOperationsWithZeroTemplateCallsWhenCircuitBreakerIsOpen() {
        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        openBreaker.onFailure(openBreaker.tryAcquirePermission());
        assertThat(openBreaker.isOpen()).isTrue();

        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, openBreaker, meterRegistry);

        assertThat(cache.get("Open0001")).isEmpty();
        assertThatCode(() -> cache.put(sampleSnapshot("Open0001", null, null))).doesNotThrowAnyException();
        assertThatCode(() -> cache.evict("Open0001")).doesNotThrowAnyException();
        assertThatCode(() -> cache.evictAll(List.of("Open0001", "Open0002"))).doesNotThrowAnyException();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
        assertThat(requestCount("error")).isZero();
        assertThat(writeFailedCount()).isZero();
        assertThat(evictRequestCount("circuit_open")).isEqualTo(2.0);
        assertThat(evictRequestCount("error")).isZero();
        assertThat(evictFailedCount()).isZero();
    }

    @Test
    void corruptJsonDeserializationDoesNotTripRedisCircuitBreaker() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:BadJson1")).thenReturn("{corrupt-json");

        RedisCircuitBreaker strictBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, strictBreaker, meterRegistry);

        // 先制造 1 次真实 Redis 故障，随后 5 次损坏 JSON 响应应视为 Redis 健康并清零连续失败，绝不触发熔断
        strictBreaker.onFailure(strictBreaker.tryAcquirePermission());
        for (int i = 0; i < 5; i++) {
            assertThat(cache.get("BadJson1")).isEmpty();
        }

        assertThat(strictBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(strictBreaker.isOpen()).isFalse();
        assertThat(requestCount("error")).isEqualTo(5.0);
        assertThat(requestCount("circuit_open")).isZero();
    }

    @Test
    void serializationFailureOnPutDoesNotTripCircuitBreakerOrTouchRedis() {
        ObjectMapper failingMapper = org.mockito.Mockito.mock(ObjectMapper.class);
        when(failingMapper.writeValueAsString(any()))
                .thenThrow(new RuntimeException("Simulated Jackson serialization error"));

        RedisCircuitBreaker strictBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, failingMapper, props, strictBreaker, meterRegistry);

        assertThatCode(() -> cache.put(sampleSnapshot("SerErr01", null, null))).doesNotThrowAnyException();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(strictBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(writeFailedCount()).isEqualTo(1.0);
    }

    @Test
    void repeatedRedisFailuresTripCircuitBreakerAndShortCircuitSubsequentCalls() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("cl:route:Trip0001"))
                .thenThrow(new RedisConnectionFailureException("Redis timeout"));

        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, breaker, meterRegistry);

        assertThat(cache.get("Trip0001")).isEmpty();
        assertThat(cache.get("Trip0001")).isEmpty();
        assertThat(breaker.isOpen()).isTrue();

        // 熔断打开后再次 get 必须直接短路，不再触碰 Redis
        assertThat(cache.get("Trip0001")).isEmpty();
        verify(valueOperations, times(2)).get("cl:route:Trip0001");
        assertThat(requestCount("error")).isEqualTo(2.0);
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
    }

    @Test
    void evictAllStopsRemainingBatchesImmediatelyOnceCircuitBreakerTrips() {
        when(stringRedisTemplate.delete(anyCollection()))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis outage on batch 1"));

        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        L2RouteCacheProperties props = new L2RouteCacheProperties(true, "cl:route:", 300, 60);
        RedisRouteCache cache = new RedisRouteCache(stringRedisTemplate, objectMapper, props, breaker, meterRegistry);

        List<String> shortCodes = IntStream.rangeClosed(1, 1010)
                .mapToObj(i -> String.format("Code%04d", i))
                .toList();

        assertThatCode(() -> cache.evictAll(shortCodes)).doesNotThrowAnyException();

        verify(stringRedisTemplate, times(1)).delete(anyCollection());
        assertThat(breaker.isOpen()).isTrue();
        assertThat(evictRequestCount("error")).isEqualTo(1.0);
        assertThat(evictRequestCount("circuit_open")).isEqualTo(1.0);
        assertThat(evictFailedCount()).isEqualTo(1.0);
    }

    private double requestCount(String result) {
        return meterRegistry.get(RedisRouteCache.REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double writeFailedCount() {
        return meterRegistry.get(RedisRouteCache.WRITE_FAILED_METRIC)
                .counter()
                .count();
    }

    private double evictRequestCount(String result) {
        return meterRegistry.get(RedisRouteCache.EVICT_REQUESTS_METRIC)
                .tag(RedisRouteCache.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double evictFailedCount() {
        return meterRegistry.get(RedisRouteCache.EVICT_FAILED_METRIC)
                .counter()
                .count();
    }

    private static RouteSnapshot sampleSnapshot(String shortCode, LocalDateTime startAt, LocalDateTime endAt) {
        return new RouteSnapshot(
                10L,
                20L,
                shortCode,
                "wechat",
                "https://example.com/landing?utm_source=wechat",
                "ACTIVE",
                "ACTIVE",
                startAt,
                endAt
        );
    }
}
