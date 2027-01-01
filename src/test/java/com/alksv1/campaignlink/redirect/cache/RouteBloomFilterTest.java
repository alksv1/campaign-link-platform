package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.RedirectServiceTestSupport;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkCreatedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteBloomFilterTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    private static final List<String> WRITE_KEYS = List.of(
            "cl:bloom:route", "cl:bloom:route:ready", "cl:bloom:route:generation");

    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
    }

    @Test
    void computesOptimalBitSizeAndHashFunctionsWithinSafetyBounds() {
        BloomFilterProperties defaults = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, defaults, circuitBreaker, meterRegistry);

        assertThat(filter.bitSize()).isEqualTo(9_585_059L);
        assertThat(filter.hashFunctions()).isEqualTo(7);
        assertThat(filter.readySentinelKey()).isEqualTo("cl:bloom:route:ready");
        assertThat(filter.isEnabled()).isTrue();
        assertThat(filter.isReady()).isFalse();

        // 极小容量应受最小位长下界保护
        assertThat(RouteBloomFilter.optimalBitSize(1L, 0.5)).isEqualTo(RouteBloomFilter.MIN_BIT_SIZE);
        assertThat(RouteBloomFilter.optimalHashFunctions(1_000_000L, 64L)).isEqualTo(1);

        // 超大容量应封顶在 MAX_BIT_SIZE（Integer.MAX_VALUE），确保不超出 Redis 512MB 字符串限制
        assertThat(RouteBloomFilter.optimalBitSize(10_000_000_000L, 0.0001)).isEqualTo(RouteBloomFilter.MAX_BIT_SIZE);
    }

    @Test
    void computesDeterministicNonNegativeBitOffsetsInBounds() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        long[] first = filter.computeBitOffsets("AbCd1234");
        long[] second = filter.computeBitOffsets("AbCd1234");
        long[] lowerCase = filter.computeBitOffsets("abcd1234");

        assertThat(first).hasSize(7);
        assertThat(first).containsExactly(second);
        assertThat(first).isNotEqualTo(lowerCase);

        for (int i = 0; i < 200; i++) {
            long[] offsets = filter.computeBitOffsets("Code" + i + "_Az9");
            assertThat(offsets).hasSize(filter.hashFunctions());
            for (long offset : offsets) {
                assertThat(offset).isBetween(0L, filter.bitSize() - 1);
            }
        }
    }

    @Test
    void bypassesRedisCompletelyWhenDisabled() {
        BloomFilterProperties disabledProps = new BloomFilterProperties(false, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, disabledProps, circuitBreaker, meterRegistry);

        assertThat(filter.isEnabled()).isFalse();
        assertThat(filter.mightContain("AbCd1234")).isTrue();
        filter.add("AbCd1234");
        assertThat(filter.addAll(List.of("AbCd1234", "EfGh5678"))).isTrue();
        assertThat(filter.beginWarmup()).isFalse();
        assertThat(filter.markReady()).isFalse();
        assertThat(filter.isReady()).isFalse();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("bypass")).isEqualTo(1.0);
        assertThat(requestCount("passed")).isZero();
        assertThat(requestCount("rejected")).isZero();
        assertThat(requestCount("not_ready")).isZero();
        assertThat(requestCount("error")).isZero();
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    void passesNullOrBlankShortCodeWithoutTouchingRedisOrPollutingMetrics() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThat(filter.mightContain(null)).isTrue();
        assertThat(filter.mightContain("")).isTrue();
        assertThat(filter.mightContain("   ")).isTrue();
        filter.add(null);
        filter.add("");
        filter.add("   ");
        assertThat(filter.addAll(null)).isTrue();
        assertThat(filter.addAll(List.of())).isTrue();
        assertThat(filter.addAll(Arrays.asList(null, "", "   "))).isTrue();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("passed")).isZero();
        assertThat(requestCount("rejected")).isZero();
        assertThat(requestCount("bypass")).isZero();
        assertThat(requestCount("not_ready")).isZero();
        assertThat(requestCount("error")).isZero();
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    void failsOpenWithNotReadyBeforeWarmupCompletes() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThat(filter.isReady()).isFalse();
        assertThat(filter.mightContain("NoWarm01")).isTrue();

        verifyNoInteractions(stringRedisTemplate);
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        assertThat(requestCount("passed")).isZero();
        assertThat(requestCount("rejected")).isZero();
    }

    @Test
    void returnsRejectedAndPassedUsingSingleRttCheckBitsLuaScript() {
        assertThat(RouteBloomFilter.CHECK_BITS_SCRIPT.getResultType()).isEqualTo(Long.class);
        assertThat(RouteBloomFilter.CHECK_BITS_SCRIPT.getScriptAsString())
                .contains("EXISTS")
                .contains("KEYS[2]")
                .contains("return -1")
                .contains("GETBIT")
                .contains("return 0")
                .contains("return 1");

        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        prepareWarmup(filter);

        assertThat(filter.markReady()).isTrue();
        assertThat(filter.isReady()).isTrue();
        verify(stringRedisTemplate).execute(RouteBloomFilter.MARK_READY_SCRIPT, WRITE_KEYS, "token");

        Object[] absentArgs = toArgs(filter.computeBitOffsets("Absent01"));
        Object[] presentArgs = toArgs(filter.computeBitOffsets("Presnt01"));
        List<String> expectedKeys = List.of("cl:bloom:route", "cl:bloom:route:ready");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), eq(absentArgs)))
                .thenReturn(0L);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), eq(presentArgs)))
                .thenReturn(1L);

        assertThat(filter.mightContain("Absent01")).isFalse();
        assertThat(filter.mightContain("Presnt01")).isTrue();

        assertThat(requestCount("rejected")).isEqualTo(1.0);
        assertThat(requestCount("passed")).isEqualTo(1.0);
        assertThat(requestCount("error")).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void failsOpenAndIncrementsErrorOnRedisExceptionOrNullResultDuringCheck() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis outage"))
                .thenReturn(null);

        assertThat(filter.mightContain("ErrChk01")).isTrue();
        assertThat(filter.mightContain("NullCk01")).isTrue();

        assertThat(requestCount("error")).isEqualTo(2.0);
        assertThat(requestCount("rejected")).isZero();
        assertThat(requestCount("passed")).isZero();
    }

    @Test
    void addsSingleShortCodeAtomicallyWithAddBitsLuaScript() {
        assertThat(RouteBloomFilter.ADD_BITS_SCRIPT.getResultType()).isEqualTo(Long.class);
        assertThat(RouteBloomFilter.ADD_BITS_SCRIPT.getScriptAsString())
                .contains("SETBIT")
                .contains("return 1");

        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        Object[] expectedArgs = toArgs(filter.computeBitOffsets("AddOne01"));

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), eq(expectedArgs)))
                .thenReturn(1L);

        filter.add("AddOne01");

        verify(stringRedisTemplate).execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), eq(expectedArgs));
        assertThat(filter.isReady()).isTrue();
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void marksNotReadyOnAddFailureToPreventSilentFalseNegatives() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        assertThat(filter.isReady()).isTrue();

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Transient Redis write failure"));

        assertThat(filter.add("NewLnk01")).isFalse();
        assertThat(filter.isDirty()).isTrue();
        verify(stringRedisTemplate).delete(List.of("cl:bloom:route:ready", "cl:bloom:route:generation"));

        assertThat(writeFailedCount()).isEqualTo(1.0);
        assertThat(filter.isReady()).isFalse();

        // 写入失败降级为 not_ready 后，后续查询必须直接 fail-open 放行，避免对新建短码产生假阴性 404
        assertThat(filter.mightContain("NewLnk01")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        verify(stringRedisTemplate, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsSharedReadinessInvalidationWhenAddFailureTripsCircuitBreaker() {
        RedisCircuitBreaker singleFailureBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, singleFailureBreaker, meterRegistry);

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Redis dead"));

        assertThat(filter.add("TripAdd1")).isFalse();
        assertThat(singleFailureBreaker.isOpen()).isTrue();
        assertThat(filter.isReady()).isFalse();
        assertThat(filter.isDirty()).isTrue();
        verify(stringRedisTemplate, never()).delete(anyList());
    }

    @Test
    void missingBitmapWithReadySentinelFailsOpenBeforeReadingBits() {
        String lookup = RouteBloomFilter.CHECK_BITS_SCRIPT.getScriptAsString();
        assertThat(lookup).containsSubsequence("redis.call('GET', KEYS[2]) ~= '1' or redis.call('EXISTS', KEYS[1]) == 0",
                "return -1", "redis.call('GETBIT'");
        assertThat(RouteBloomFilter.ADD_BITS_SCRIPT.getScriptAsString())
                .containsSubsequence("redis.call('EXISTS', KEYS[1]) == 0", "redis.call('DEL', KEYS[2], KEYS[3])", "SETBIT");
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, false, 2);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(-1L);

        assertThat(filter.mightContain("Valid001")).isTrue();
        assertThat(filter.isReady()).isFalse();
        assertThat(requestCount("rejected")).isZero();
    }

    @Test
    void firstWriteAfterBitmapLossTriggersRecoveryWithoutWaitingForALookup() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, false, 2);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), any(Object[].class)))
                .thenReturn(-1L);

        assertThat(filter.add("New00001")).isTrue();
        assertThat(filter.isReady()).isFalse();
        assertThat(filter.mightContain("Old00001")).isTrue();
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    void failedInvalidationDuringWarmupPreventsPublishingIncompleteBitmap() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, true, 2);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), eq(WRITE_KEYS),
                eq("clean"), any(String.class))).thenReturn("before");
        assertThat(filter.beginWarmup()).isTrue();
        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), any(Object[].class)))
                .thenReturn(null);
        when(stringRedisTemplate.delete(List.of("cl:bloom:route:ready", "cl:bloom:route:generation")))
                .thenThrow(new RedisConnectionFailureException("Redis unreachable"));

        assertThat(filter.add("Missed01")).isFalse();
        assertThat(filter.markReady()).isFalse();
        assertThat(filter.isReady()).isFalse();
        assertThat(filter.isDirty()).isTrue();
        verify(stringRedisTemplate, never()).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), any(String.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void chunksAddAllIntoBoundedLuaEvalBatchesAndDeduplicatesInputs() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        assertThat(filter.hashFunctions()).isEqualTo(7);

        // 300 个唯一短码 * 7 个哈希位 = 2100 个偏移，按 ADD_BATCH_MAX_OFFSETS=2000 切分为 2 次 Lua EVAL（2000 + 100）
        List<String> input = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            input.add("Batch_" + i);
        }
        // 混入重复项和空值，应被去重过滤
        input.add("Batch_0");
        input.add(null);
        input.add("   ");

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), any(Object[].class)))
                .thenReturn(1L);

        boolean ok = filter.addAll(input);

        assertThat(ok).isTrue();
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(stringRedisTemplate, times(2))
                .execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(WRITE_KEYS), argsCaptor.capture());
        List<Object[]> batches = argsCaptor.getAllValues();
        assertThat(batches.get(0)).hasSize(RouteBloomFilter.ADD_BATCH_MAX_OFFSETS);
        assertThat(batches.get(1)).hasSize(100);
        assertThat(writeFailedCount()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void returnsFalseAndMarksNotReadyWhenAddAllFailsOnRedisException() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        assertThat(filter.isReady()).isTrue();

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Redis down during batch add"));

        assertThat(filter.addAll(List.of("FailB001", "FailB002"))).isFalse();
        assertThat(filter.isReady()).isFalse();
        assertThat(writeFailedCount()).isEqualTo(1.0);
    }

    @Test
    void checksRedisConnectivitySafely() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        when(stringRedisTemplate.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), eq(WRITE_KEYS),
                eq("clean"), any(String.class)))
                .thenThrow(new RedisConnectionFailureException("Redis unreachable"))
                .thenReturn("token");
        when(stringRedisTemplate.execute(RouteBloomFilter.MARK_READY_SCRIPT, WRITE_KEYS, "token")).thenReturn(1L);

        assertThat(filter.beginWarmup()).isFalse();
        assertThat(filter.markReady()).isFalse();
        assertThat(filter.beginWarmup()).isTrue();
        assertThat(filter.markReady()).isTrue();
        assertThat(filter.isReady()).isTrue();
        verify(stringRedisTemplate).execute(RouteBloomFilter.MARK_READY_SCRIPT, WRITE_KEYS, "token");
        filter.markNotReady();
        assertThat(filter.isReady()).isFalse();
    }

    @Test
    void rejectsInvalidBloomFilterProperties() {
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, true, 1000, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, null, 1000, 0.01, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "   ", 1000, 0.01, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 0, 0.01, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", -5, 0.01, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.0, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, 1.0, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, -0.01, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, Double.NaN, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, Double.POSITIVE_INFINITY, true, 1000))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BloomFilterProperties(true, "cl:bloom:route", 1000, 0.01, true, -10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void eventListenerForwardsCreatedShortCodeAndSwallowsErrorsSafely() {
        RouteBloomFilter mockFilter = mock(RouteBloomFilter.class);
        RouteBloomFilterEventListener listener = new RouteBloomFilterEventListener(mockFilter);

        listener.onTrackingLinkCreated(null);
        verifyNoInteractions(mockFilter);

        listener.onTrackingLinkCreated(new TrackingLinkCreatedEvent(10L, "Evnt0001"));
        verify(mockFilter).add("Evnt0001");

        doThrow(new RuntimeException("unexpected failure")).when(mockFilter).add("Evnt0002");
        assertThatCode(() -> listener.onTrackingLinkCreated(new TrackingLinkCreatedEvent(11L, "Evnt0002")))
                .doesNotThrowAnyException();
    }

    @Test
    void shortCircuitsLookupWriteAndConnectivityWhenCircuitBreakerIsOpen() {
        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        openBreaker.tryAcquirePermission();
        openBreaker.onFailure();
        assertThat(openBreaker.isOpen()).isTrue();

        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, openBreaker, meterRegistry);
        assertThat(filter.isReady()).isTrue();

        // 1. mightContain 熔断短路必须 strict fail-open 返回 true 且 0 次访问 Redis
        assertThat(filter.mightContain("OpenBl01")).isTrue();
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
        assertThat(filter.isReady()).isTrue();

        // 2. add 熔断短路必须返回 false、记录写失败指标，并将 ready 翻转为 false（防止零假阴性被破坏）
        assertThat(filter.add("NewOpen1")).isFalse();
        assertThat(filter.isReady()).isFalse();
        assertThat(writeFailedCount()).isEqualTo(1.0);

        // 3. 熔断打开时 markReady() 不得触碰 Redis，且必须保持 ready=false
        assertThat(filter.markReady()).isFalse();
        assertThat(filter.isReady()).isFalse();

        // 4. 在就绪实例上验证 addAll 短路同样返回 false、记录写失败并将 ready 翻转为 false
        RouteBloomFilter batchFilter = new RouteBloomFilter(stringRedisTemplate, props, openBreaker, meterRegistry);
        assertThat(batchFilter.isReady()).isTrue();
        assertThat(batchFilter.addAll(List.of("BatchO01", "BatchO02"))).isFalse();
        assertThat(batchFilter.isReady()).isFalse();
        assertThat(writeFailedCount()).isEqualTo(2.0);

        assertThat(filter.isDirty()).isTrue();
        assertThat(filter.beginWarmup()).isFalse();

        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void normalLuaResponsesResetFailuresWhileRepeatedRedisErrorsTripCircuitBreaker() {
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, breaker, meterRegistry);

        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(0L)
                .thenReturn(1L)
                .thenThrow(new RedisConnectionFailureException("Redis timeout 1"))
                .thenThrow(new RedisConnectionFailureException("Redis timeout 2"));

        // 先有 1 次失败，随后 Lua 返回 0L 与 1L 都证明 Redis 健康，重置失败计数不触发熔断
        breaker.tryAcquirePermission();
        breaker.onFailure();
        assertThat(filter.mightContain("MissOk01")).isFalse();
        breaker.tryAcquirePermission();
        breaker.onFailure();
        assertThat(filter.mightContain("HitOk001")).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        // 连续 2 次 Redis 异常触发熔断打开，第 3 次查询直接短路返回 true（0 次访问 Redis）
        assertThat(filter.mightContain("Fail0001")).isTrue();
        assertThat(filter.mightContain("Fail0002")).isTrue();
        assertThat(breaker.isOpen()).isTrue();

        assertThat(filter.mightContain("Short001")).isTrue();
        verify(stringRedisTemplate, times(4))
                .execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class));
        assertThat(requestCount("error")).isEqualTo(2.0);
        assertThat(requestCount("circuit_open")).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void flipsNotReadyAndFailsOpenWhenSentinelMissingAfterRedisFlush() {
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC)
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, breaker, meterRegistry);
        prepareWarmup(filter);
        assertThat(filter.markReady()).isTrue();
        assertThat(filter.isReady()).isTrue();

        List<String> expectedKeys = List.of("cl:bloom:route", "cl:bloom:route:ready");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), any(Object[].class)))
                .thenReturn(-1L);

        // 先模拟一次历史失败，验证返回 -1 时 Redis 本身健康会调用 onSuccess() 重置失败计数而非触发熔断
        breaker.tryAcquirePermission();
        breaker.onFailure();

        // Redis 重启/清空后哨兵键缺失：Lua 返回 -1 -> 翻转 ready=false、记 not_ready、fail-open 返回 true（零假 404）
        assertThat(filter.mightContain("Flushed1")).isTrue();
        assertThat(filter.isReady()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        assertThat(requestCount("rejected")).isZero();
        assertThat(requestCount("passed")).isZero();
        assertThat(requestCount("error")).isZero();

        // 后续查询直接本地短路 not_ready，0 次再访问 Redis
        assertThat(filter.mightContain("Flushed2")).isTrue();
        assertThat(filter.mightContain("Flushed3")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(3.0);
        verify(stringRedisTemplate, times(1))
                .execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), any(Object[].class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void partialBitmapFromAddOrAddAllNeverSetsSentinelAndStaysFailOpen() {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:links", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        assertThat(filter.readySentinelKey()).isEqualTo("cl:bloom:links:ready");
        prepareWarmup(filter);
        assertThat(filter.markReady()).isTrue();
        verify(stringRedisTemplate).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token"));

        // Redis 清空后写入局部位图不能发布就绪哨兵。
        List<String> keys = List.of("cl:bloom:links", "cl:bloom:links:ready", "cl:bloom:links:generation");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(keys), any(Object[].class)))
                .thenReturn(1L);
        assertThat(filter.add("NewLink1")).isTrue();
        assertThat(filter.addAll(List.of("NewLink2", "NewLink3"))).isTrue();
        verify(stringRedisTemplate).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token"));

        // 此时哨兵键仍缺失，对存量老短码查询原子返回 -1 -> 翻转 ready=false 并 fail-open 放行
        List<String> expectedCheckKeys = List.of("cl:bloom:links", "cl:bloom:links:ready");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedCheckKeys), any(Object[].class)))
                .thenReturn(-1L);
        assertThat(filter.mightContain("OldLink1")).isTrue();
        assertThat(filter.isReady()).isFalse();
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        assertThat(requestCount("rejected")).isZero();

        // 再次新建短码写入局部 BitMap 绝不会恢复哨兵键或将 ready 翻回 true
        assertThat(filter.add("NewLink4")).isTrue();
        assertThat(filter.isReady()).isFalse();
        verify(stringRedisTemplate).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token"));

        // 后续查询继续本地短路 not_ready（0 次额外 Redis 查询）
        assertThat(filter.mightContain("OldLink2")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(2.0);
        verify(stringRedisTemplate, times(1))
                .execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedCheckKeys), any(Object[].class));
    }

    @Test
    void markReadyWritesSentinelKeyAndStaysNotReadyOnRedisErrorOrCircuitOpen() {
        RedirectServiceTestSupport.MutableClock clock =
                RedirectServiceTestSupport.mutableClock(Instant.parse("2026-06-15T04:00:00Z"));
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                clock
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:links", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, breaker, meterRegistry);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(),
                eq("clean"), any(String.class))).thenReturn("token");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token")))
                .thenThrow(new RedisConnectionFailureException("Redis write timeout"))
                .thenReturn(1L);

        assertThat(filter.beginWarmup()).isTrue();

        assertThat(filter.markReady()).isFalse();
        assertThat(filter.isReady()).isFalse();
        assertThat(breaker.isOpen()).isTrue();

        // 2. 熔断打开期间再次调用 markReady()：直接短路返回 false，ready 保持 false，不触碰 Redis
        assertThat(filter.markReady()).isFalse();
        assertThat(filter.isReady()).isFalse();
        verify(stringRedisTemplate).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token"));

        // 未就绪期间查询短路 not_ready
        assertThat(filter.mightContain("NoSent01")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        verify(stringRedisTemplate, never()).execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class));

        // 3. 冷却期结束后恢复写入：哨兵键写入成功，ready 置为 true，熔断器恢复 CLOSED
        clock.advance(Duration.ofSeconds(10).plusMillis(1));
        assertThat(filter.beginWarmup()).isTrue();
        assertThat(filter.markReady()).isTrue();
        assertThat(filter.isReady()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        verify(stringRedisTemplate, times(2)).execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void warmupOnStartupFalseFailsOpenAgainstMissingSentinelAndFiltersWhenSentinelPresent() {
        List<String> expectedKeys = List.of("cl:bloom:route", "cl:bloom:route:ready");

        // 场景 1：warmupOnStartup=false 面对空 Redis（哨兵键缺失）-> 首次原子查询返回 -1，翻转 ready=false 并 fail-open
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter coldFilter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        assertThat(coldFilter.isReady()).isTrue();

        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), any(Object[].class)))
                .thenReturn(-1L);

        assertThat(coldFilter.mightContain("ColdLnk1")).isTrue();
        assertThat(coldFilter.isReady()).isFalse();
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        assertThat(requestCount("rejected")).isZero();

        // 后续查询直接本地短路 not_ready，不再访问 Redis
        assertThat(coldFilter.mightContain("ColdLnk2")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(2.0);
        verify(stringRedisTemplate, times(1))
                .execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), any(Object[].class));

        // 场景 2：warmupOnStartup=false 面对已预热 Redis（哨兵键存在）-> 正常返回 0/1 并保持 ready=true
        SimpleMeterRegistry prewarmedRegistry = new SimpleMeterRegistry();
        RouteBloomFilter prewarmedFilter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, prewarmedRegistry);
        assertThat(prewarmedFilter.isReady()).isTrue();

        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(expectedKeys), any(Object[].class)))
                .thenReturn(0L)
                .thenReturn(1L);

        assertThat(prewarmedFilter.mightContain("MissPre1")).isFalse();
        assertThat(prewarmedFilter.mightContain("HitPre01")).isTrue();
        assertThat(prewarmedFilter.isReady()).isTrue();
        assertThat(prewarmedRegistry.get(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "rejected").counter().count()).isEqualTo(1.0);
        assertThat(prewarmedRegistry.get(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "passed").counter().count()).isEqualTo(1.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void handlesConcurrentMissingSentinelResponsesAtomicallyWithoutFalseRejection() throws Exception {
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        int threads = 4;
        CountDownLatch allInsideRedis = new CountDownLatch(threads);
        CountDownLatch releaseRedis = new CountDownLatch(1);
        when(stringRedisTemplate.execute(
                same(RouteBloomFilter.CHECK_BITS_SCRIPT),
                eq(List.of("cl:bloom:route", "cl:bloom:route:ready")),
                any(Object[].class)
        )).thenAnswer(invocation -> {
            allInsideRedis.countDown();
            releaseRedis.await(5, TimeUnit.SECONDS);
            return -1L;
        });

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String code = "Conc000" + i;
                futures.add(pool.submit(() -> filter.mightContain(code)));
            }
            assertThat(allInsideRedis.await(5, TimeUnit.SECONDS)).isTrue();
            releaseRedis.countDown();

            for (Future<Boolean> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isTrue();
            }
        }

        assertThat(filter.isReady()).isFalse();
        assertThat(requestCount("not_ready")).isEqualTo(threads);
        assertThat(requestCount("rejected")).isZero();

        // 全部并发线程完成后，后续查询必须 0 次触碰 Redis
        assertThat(filter.mightContain("AfterCn1")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(threads + 1.0);
        verify(stringRedisTemplate, times(threads))
                .execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(List.of("cl:bloom:route", "cl:bloom:route:ready")), any(Object[].class));
    }

    private void prepareWarmup(RouteBloomFilter filter) {
        when(stringRedisTemplate.execute(same(RouteBloomFilter.BEGIN_WARMUP_SCRIPT), anyList(),
                eq("clean"), any(String.class))).thenReturn("token");
        when(stringRedisTemplate.execute(same(RouteBloomFilter.MARK_READY_SCRIPT), anyList(), eq("token")))
                .thenReturn(1L);
        assertThat(filter.beginWarmup()).isTrue();
    }

    private static Object[] toArgs(long[] offsets) {
        Object[] args = new Object[offsets.length];
        for (int i = 0; i < offsets.length; i++) {
            args[i] = Long.toString(offsets[i]);
        }
        return args;
    }

    private double requestCount(String result) {
        return meterRegistry.get(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double writeFailedCount() {
        return meterRegistry.get(RouteBloomFilter.WRITE_FAILED_METRIC)
                .counter()
                .count();
    }
}
