package com.alksv1.campaignlink.redirect.cache;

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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteBloomFilterTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                meterRegistry
        );
    }

    @Test
    void computesOptimalBitSizeAndHashFunctionsWithinSafetyBounds() {
        BloomFilterProperties defaults = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, defaults, circuitBreaker, meterRegistry);

        assertThat(filter.bitSize()).isEqualTo(9_585_059L);
        assertThat(filter.hashFunctions()).isEqualTo(7);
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
        assertThat(filter.checkConnectivity()).isTrue();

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
                .contains("GETBIT")
                .contains("return 0")
                .contains("return 1");

        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, true, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, circuitBreaker, meterRegistry);
        filter.markReady();
        assertThat(filter.isReady()).isTrue();

        Object[] absentArgs = toArgs(filter.computeBitOffsets("Absent01"));
        Object[] presentArgs = toArgs(filter.computeBitOffsets("Presnt01"));
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(List.of("cl:bloom:route")), eq(absentArgs)))
                .thenReturn(0L);
        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), eq(List.of("cl:bloom:route")), eq(presentArgs)))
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

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(List.of("cl:bloom:route")), eq(expectedArgs)))
                .thenReturn(1L);

        filter.add("AddOne01");

        verify(stringRedisTemplate).execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(List.of("cl:bloom:route")), eq(expectedArgs));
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

        assertThatCode(() -> filter.add("NewLnk01")).doesNotThrowAnyException();

        assertThat(writeFailedCount()).isEqualTo(1.0);
        assertThat(filter.isReady()).isFalse();

        // 写入失败降级为 not_ready 后，后续查询必须直接 fail-open 放行，避免对新建短码产生假阴性 404
        assertThat(filter.mightContain("NewLnk01")).isTrue();
        assertThat(requestCount("not_ready")).isEqualTo(1.0);
        verify(stringRedisTemplate, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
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

        when(stringRedisTemplate.execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(List.of("cl:bloom:route")), any(Object[].class)))
                .thenReturn(1L);

        boolean ok = filter.addAll(input);

        assertThat(ok).isTrue();
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(stringRedisTemplate, times(2))
                .execute(same(RouteBloomFilter.ADD_BITS_SCRIPT), eq(List.of("cl:bloom:route")), argsCaptor.capture());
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

        when(stringRedisTemplate.hasKey("cl:bloom:route"))
                .thenReturn(Boolean.FALSE)
                .thenThrow(new RedisConnectionFailureException("Redis unreachable"));

        assertThat(filter.checkConnectivity()).isTrue();
        assertThat(filter.checkConnectivity()).isFalse();

        filter.markReady();
        assertThat(filter.isReady()).isTrue();
        filter.markNotReady();
        assertThat(filter.isReady()).isFalse();
    }

    @Test
    void rejectsInvalidBloomFilterProperties() {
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
                () -> 1_000_000_000L
        );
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

        // 3. 重新置为 ready 后验证 addAll 短路同样返回 false、记录写失败并将 ready 翻转为 false
        filter.markReady();
        assertThat(filter.addAll(List.of("BatchO01", "BatchO02"))).isFalse();
        assertThat(filter.isReady()).isFalse();
        assertThat(writeFailedCount()).isEqualTo(2.0);

        // 4. checkConnectivity 短路返回 false
        assertThat(filter.checkConnectivity()).isFalse();

        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void normalLuaResponsesResetFailuresWhileRepeatedRedisErrorsTripCircuitBreaker() {
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        BloomFilterProperties props = new BloomFilterProperties(true, "cl:bloom:route", 1_000_000L, 0.01, false, 1000);
        RouteBloomFilter filter = new RouteBloomFilter(stringRedisTemplate, props, breaker, meterRegistry);

        when(stringRedisTemplate.execute(same(RouteBloomFilter.CHECK_BITS_SCRIPT), anyList(), any(Object[].class)))
                .thenReturn(0L)
                .thenReturn(1L)
                .thenThrow(new RedisConnectionFailureException("Redis timeout 1"))
                .thenThrow(new RedisConnectionFailureException("Redis timeout 2"));

        // 先有 1 次失败，随后 Lua 返回 0L 与 1L 都证明 Redis 健康，重置失败计数不触发熔断
        breaker.onFailure();
        assertThat(filter.mightContain("MissOk01")).isFalse();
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
