package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteDistributedLockTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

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
    void bypassesRedisCompletelyWhenDisabled() {
        DistributedLockProperties disabledProps = new DistributedLockProperties(false, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, disabledProps, circuitBreaker, meterRegistry);

        RouteDistributedLock.LockAttempt attempt = lock.tryAcquire("AbCd1234");
        lock.release("AbCd1234", "any-token");

        assertThat(attempt.status()).isEqualTo(RouteDistributedLock.Status.BYPASSED);
        assertThat(attempt.token()).isNull();
        verifyNoInteractions(stringRedisTemplate);
        assertThat(acquireCount("bypass")).isEqualTo(1.0);
        assertThat(acquireCount("acquired")).isZero();
        assertThat(acquireCount("contended")).isZero();
        assertThat(acquireCount("error")).isZero();
        assertThat(releaseCount("released")).isZero();
        assertThat(releaseCount("expired")).isZero();
        assertThat(releaseCount("error")).isZero();
    }

    @Test
    void skipsRedisAndMetricsForNullOrBlankShortCodeAndBlankToken() {
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThat(lock.tryAcquire(null).status()).isEqualTo(RouteDistributedLock.Status.BYPASSED);
        assertThat(lock.tryAcquire("").status()).isEqualTo(RouteDistributedLock.Status.BYPASSED);
        assertThat(lock.tryAcquire("   ").status()).isEqualTo(RouteDistributedLock.Status.BYPASSED);

        lock.release(null, "tok-1");
        lock.release("", "tok-1");
        lock.release("   ", "tok-1");
        lock.release("AbCd1234", null);
        lock.release("AbCd1234", "");
        lock.release("AbCd1234", "   ");

        verifyNoInteractions(stringRedisTemplate);
        assertThat(acquireCount("acquired")).isZero();
        assertThat(acquireCount("contended")).isZero();
        assertThat(acquireCount("bypass")).isZero();
        assertThat(acquireCount("error")).isZero();
        assertThat(releaseCount("released")).isZero();
        assertThat(releaseCount("expired")).isZero();
        assertThat(releaseCount("error")).isZero();
    }

    @Test
    void acquiresLockAtomicallyWithConfiguredKeyPrefixLeaseAndUniqueUuidToken() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("cl:lock:route:Hot00001"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenReturn(Boolean.TRUE);
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        RouteDistributedLock.LockAttempt first = lock.tryAcquire("Hot00001");
        RouteDistributedLock.LockAttempt second = lock.tryAcquire("Hot00001");

        assertThat(first.status()).isEqualTo(RouteDistributedLock.Status.ACQUIRED);
        assertThat(second.status()).isEqualTo(RouteDistributedLock.Status.ACQUIRED);
        assertThat(first.token()).isNotBlank();
        assertThat(second.token()).isNotBlank();
        assertThat(first.token()).isNotEqualTo(second.token());
        assertThatCode(() -> UUID.fromString(first.token())).doesNotThrowAnyException();
        assertThatCode(() -> UUID.fromString(second.token())).doesNotThrowAnyException();

        ArgumentCaptor<String> tokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations, times(2))
                .setIfAbsent(eq("cl:lock:route:Hot00001"), tokenCaptor.capture(), eq(Duration.ofMillis(3000)));
        assertThat(tokenCaptor.getAllValues()).containsExactly(first.token(), second.token());
        assertThat(acquireCount("acquired")).isEqualTo(2.0);
        assertThat(acquireCount("contended")).isZero();
        assertThat(acquireCount("error")).isZero();
    }

    @Test
    void returnsContendedWhenLockIsHeldByAnotherInstance() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("cl:lock:route:Busy0001"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenReturn(Boolean.FALSE)
                .thenReturn(null);
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        RouteDistributedLock.LockAttempt falseAttempt = lock.tryAcquire("Busy0001");
        RouteDistributedLock.LockAttempt nullAttempt = lock.tryAcquire("Busy0001");

        assertThat(falseAttempt.status()).isEqualTo(RouteDistributedLock.Status.CONTENDED);
        assertThat(falseAttempt.token()).isNull();
        assertThat(nullAttempt.status()).isEqualTo(RouteDistributedLock.Status.CONTENDED);
        assertThat(nullAttempt.token()).isNull();
        assertThat(acquireCount("contended")).isEqualTo(2.0);
        assertThat(acquireCount("acquired")).isZero();
        assertThat(acquireCount("error")).isZero();
    }

    @Test
    void degradesToErrorImmediatelyWhenRedisThrowsOnAcquire() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("cl:lock:route:ErrAcq01"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis timeout"));
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        RouteDistributedLock.LockAttempt attempt = lock.tryAcquire("ErrAcq01");

        assertThat(attempt.status()).isEqualTo(RouteDistributedLock.Status.ERROR);
        assertThat(attempt.token()).isNull();
        assertThat(acquireCount("error")).isEqualTo(1.0);
        assertThat(acquireCount("contended")).isZero();
        assertThat(acquireCount("acquired")).isZero();
    }

    @Test
    void releasesLockAtomicallyWithLuaScriptComparingTokenBeforeDelete() {
        assertThat(RouteDistributedLock.UNLOCK_SCRIPT.getResultType()).isEqualTo(Long.class);
        assertThat(RouteDistributedLock.UNLOCK_SCRIPT.getScriptAsString())
                .contains("redis.call('GET', KEYS[1]) == ARGV[1]")
                .contains("redis.call('DEL', KEYS[1])")
                .contains("return 0");

        when(stringRedisTemplate.execute(
                same(RouteDistributedLock.UNLOCK_SCRIPT),
                eq(List.of("cl:lock:route:Hot00001")),
                eq("token-owner-1")
        )).thenReturn(1L);
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        lock.release("Hot00001", "token-owner-1");

        verify(stringRedisTemplate).execute(
                same(RouteDistributedLock.UNLOCK_SCRIPT),
                eq(List.of("cl:lock:route:Hot00001")),
                eq("token-owner-1")
        );
        assertThat(releaseCount("released")).isEqualTo(1.0);
        assertThat(releaseCount("expired")).isZero();
        assertThat(releaseCount("error")).isZero();
    }

    @Test
    void recordsExpiredWithoutThrowingWhenLockAlreadyExpiredOrOwnedByAnotherInstance() {
        when(stringRedisTemplate.execute(
                same(RouteDistributedLock.UNLOCK_SCRIPT),
                eq(List.of("cl:lock:route:Exp00001")),
                eq("stale-token")
        )).thenReturn(0L).thenReturn(null);
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThatCode(() -> lock.release("Exp00001", "stale-token")).doesNotThrowAnyException();
        assertThatCode(() -> lock.release("Exp00001", "stale-token")).doesNotThrowAnyException();

        assertThat(releaseCount("expired")).isEqualTo(2.0);
        assertThat(releaseCount("released")).isZero();
        assertThat(releaseCount("error")).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void degradesGracefullyWithoutThrowingWhenRedisThrowsOnRelease() {
        when(stringRedisTemplate.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis release failure"));
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThatCode(() -> lock.release("ErrRel01", "token-1")).doesNotThrowAnyException();

        assertThat(releaseCount("error")).isEqualTo(1.0);
        assertThat(releaseCount("released")).isZero();
        assertThat(releaseCount("expired")).isZero();
    }

    @Test
    void exposesRetryConfigAndIncrementsFallbackCounter() {
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 2500, 4, 25);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, circuitBreaker, meterRegistry);

        assertThat(lock.retryMaxAttempts()).isEqualTo(4);
        assertThat(lock.retryWaitMs()).isEqualTo(25L);
        assertThat(fallbackCount()).isZero();

        lock.recordFallback();
        lock.recordFallback();
        assertThat(fallbackCount()).isEqualTo(2.0);
    }

    @Test
    void rejectsInvalidDistributedLockProperties() {
        assertThatThrownBy(() -> new DistributedLockProperties(true, null, 3000, 5, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "   ", 3000, 5, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "cl:lock:route:", 0, 5, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "cl:lock:route:", -100, 5, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "cl:lock:route:", 3000, -1, 30))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, -10))
                .isInstanceOf(IllegalArgumentException.class);

        // retryMaxAttempts == 0 是合法边界值（表示竞争时不做退避重试，直接 fail-open 回源）
        DistributedLockProperties zeroRetryProps = new DistributedLockProperties(true, "cl:lock:route:", 3000, 0, 30);
        assertThat(zeroRetryProps.retryMaxAttempts()).isZero();
    }

    @Test
    void shortCircuitsAcquireAndReleaseWithZeroRedisCallsWhenCircuitBreakerIsOpen() {
        RedisCircuitBreaker openBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        openBreaker.onFailure(openBreaker.tryAcquirePermission());
        assertThat(openBreaker.isOpen()).isTrue();

        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, openBreaker, meterRegistry);

        RouteDistributedLock.LockAttempt attempt = lock.tryAcquire("OpenLk01");
        assertThatCode(() -> lock.release("OpenLk01", "tok-open")).doesNotThrowAnyException();

        assertThat(attempt.status()).isEqualTo(RouteDistributedLock.Status.CIRCUIT_OPEN);
        assertThat(attempt.token()).isNull();
        verifyNoInteractions(stringRedisTemplate);
        assertThat(acquireCount("circuit_open")).isEqualTo(1.0);
        assertThat(acquireCount("error")).isZero();
        assertThat(releaseCount("circuit_open")).isEqualTo(1.0);
        assertThat(releaseCount("error")).isZero();
    }

    @Test
    void contendedLockResponsesDoNotTripCircuitBreakerWhileRedisErrorsDo() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("cl:lock:route:Cont0001"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenReturn(Boolean.FALSE);

        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                () -> 1_000_000_000L
        );
        DistributedLockProperties props = new DistributedLockProperties(true, "cl:lock:route:", 3000, 5, 30);
        RouteDistributedLock lock = new RouteDistributedLock(stringRedisTemplate, props, breaker, meterRegistry);

        // 先制造 1 次故障，随后多次 CONTENDED 说明 Redis 正常响应，必须清零连续失败且绝不触发熔断
        breaker.onFailure(breaker.tryAcquirePermission());
        for (int i = 0; i < 5; i++) {
            assertThat(lock.tryAcquire("Cont0001").status()).isEqualTo(RouteDistributedLock.Status.CONTENDED);
        }
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(acquireCount("contended")).isEqualTo(5.0);

        // 连续 2 次 Redis 异常触发熔断打开，第 3 次短路不再访问 Redis
        when(valueOperations.setIfAbsent(eq("cl:lock:route:ErrLk001"), any(String.class), eq(Duration.ofMillis(3000))))
                .thenThrow(new RedisConnectionFailureException("Redis timeout"));
        assertThat(lock.tryAcquire("ErrLk001").status()).isEqualTo(RouteDistributedLock.Status.ERROR);
        assertThat(lock.tryAcquire("ErrLk001").status()).isEqualTo(RouteDistributedLock.Status.ERROR);
        assertThat(breaker.isOpen()).isTrue();

        assertThat(lock.tryAcquire("ErrLk001").status()).isEqualTo(RouteDistributedLock.Status.CIRCUIT_OPEN);
        verify(valueOperations, times(2))
                .setIfAbsent(eq("cl:lock:route:ErrLk001"), any(String.class), eq(Duration.ofMillis(3000)));
        assertThat(acquireCount("error")).isEqualTo(2.0);
        assertThat(acquireCount("circuit_open")).isEqualTo(1.0);
    }

    private double acquireCount(String result) {
        return meterRegistry.get(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double releaseCount(String result) {
        return meterRegistry.get(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double fallbackCount() {
        return meterRegistry.get(RouteDistributedLock.FALLBACK_METRIC)
                .counter()
                .count();
    }
}
