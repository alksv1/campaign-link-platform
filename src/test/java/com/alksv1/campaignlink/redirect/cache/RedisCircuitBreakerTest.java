package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisCircuitBreakerTest {

    private SimpleMeterRegistry meterRegistry;
    private AtomicLong fakeNanos;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        fakeNanos = new AtomicLong(1_000_000_000L);
    }

    @Test
    void transitionsThroughFullLifecycleClosedOpenHalfOpenClosedWithDeterministicClock() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 3, Duration.ofSeconds(10), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        assertThat(breaker.isEnabled()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(stateGauge()).isEqualTo(0.0);

        // 1. CLOSED 态：2 次失败未达阈值，随后 1 次成功重置连续失败计数
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        // 2. 连续 3 次失败触发 CLOSED -> OPEN
        breaker.onFailure();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        breaker.onFailure();

        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(stateGauge()).isEqualTo(2.0);
        assertThat(transitionCount("closed", "open")).isEqualTo(1.0);

        // 3. OPEN 窗口内（未满 10s）全部短路，额外 onFailure/onSuccess 不改变 OPEN 状态
        fakeNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        breaker.onFailure();
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("closed", "open")).isEqualTo(1.0);
        assertThat(transitionCount("open", "half_open")).isZero();
        assertThat(callCount("short_circuited")).isEqualTo(2.0);

        // 4. 满 10s 后 isOpen() 只读返回 false 且不触发状态转换或消耗探测名额；首次申请许可再触发 OPEN -> HALF_OPEN
        fakeNanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("open", "half_open")).isZero();
        assertThat(callCount("probe_permitted")).isZero();

        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(stateGauge()).isEqualTo(1.0);
        assertThat(transitionCount("open", "half_open")).isEqualTo(1.0);

        // 5. HALF_OPEN 态允许第 2 个并发探测，第 3 个起被限流短路防惊群
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(callCount("probe_permitted")).isEqualTo(2.0);
        assertThat(callCount("short_circuited")).isEqualTo(3.0);

        // 6. 第 1 个探测成功，仍有 1 个探测在途，新请求继续短路且保持 HALF_OPEN
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(callCount("short_circuited")).isEqualTo(4.0);

        // 7. 第 2 个探测成功，达到 halfOpenMaxProbes=2，恢复 CLOSED
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(stateGauge()).isEqualTo(0.0);
        assertThat(transitionCount("half_open", "closed")).isEqualTo(1.0);

        // 8. 恢复 CLOSED 后正常放行
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(callCount("permitted")).isEqualTo(4.0);
    }

    @Test
    void reopensWithRefreshedOpenDurationWhenHalfOpenProbeFails() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // 触发 CLOSED -> OPEN（t = 1s）
        breaker.onFailure();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // 推进 5s（t = 6s），进入 HALF_OPEN 并放行 2 个探测
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        // 2s 后（t = 8s）探测失败，触发 HALF_OPEN -> OPEN 并以 t = 8s 刷新计时起点
        fakeNanos.addAndGet(Duration.ofSeconds(2).toNanos());
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);

        // 迟到的第 2 个探测回调不得干扰新的 OPEN 状态
        breaker.onSuccess();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);

        // t = 12s（距 t = 8s 仅 4s < 5s）：仍处于 OPEN 短路
        fakeNanos.addAndGet(Duration.ofSeconds(4).toNanos());
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // t = 13s（距 t = 8s 满 5s）：再次进入 HALF_OPEN
        fakeNanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(transitionCount("open", "half_open")).isEqualTo(2.0);
    }

    @Test
    void bypassesCircuitBreakerCompletelyWhenDisabled() {
        RedisCircuitBreakerProperties disabledProps = new RedisCircuitBreakerProperties(
                false, 1, Duration.ofSeconds(10), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(disabledProps, meterRegistry, fakeNanos::get);

        assertThat(breaker.isEnabled()).isFalse();
        for (int i = 0; i < 10; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.onFailure();
        }
        breaker.onSuccess();

        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(stateGauge()).isEqualTo(0.0);
        assertThat(callCount("bypass")).isEqualTo(10.0);
        assertThat(callCount("permitted")).isZero();
        assertThat(callCount("probe_permitted")).isZero();
        assertThat(callCount("short_circuited")).isZero();
        assertThat(transitionCount("closed", "open")).isZero();
    }

    @Test
    void enforcesSingleTransitionAndBoundedHalfOpenProbesUnderHighConcurrency() throws Exception {
        int threads = 32;
        int maxProbes = 3;
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 5, Duration.ofSeconds(10), maxProbes
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            // 阶段 1：32 线程并发上报失败，验证 CLOSED -> OPEN 仅触发 1 次
            CountDownLatch failReady = new CountDownLatch(threads);
            CountDownLatch failGo = new CountDownLatch(1);
            List<Future<?>> failFutures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                failFutures.add(executor.submit(() -> {
                    failReady.countDown();
                    failGo.await(5, TimeUnit.SECONDS);
                    breaker.onFailure();
                    return null;
                }));
            }
            assertThat(failReady.await(5, TimeUnit.SECONDS)).isTrue();
            failGo.countDown();
            for (Future<?> future : failFutures) {
                future.get(5, TimeUnit.SECONDS);
            }

            assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
            assertThat(transitionCount("closed", "open")).isEqualTo(1.0);

            // 阶段 2：推进超过 openDuration，32 线程同时竞争半开探测名额，验证严格放行 maxProbes 个且仅转换 1 次
            fakeNanos.addAndGet(Duration.ofSeconds(10).toNanos());
            CountDownLatch probeReady = new CountDownLatch(threads);
            CountDownLatch probeGo = new CountDownLatch(1);
            AtomicInteger permittedCount = new AtomicInteger(0);
            List<Future<?>> probeFutures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                probeFutures.add(executor.submit(() -> {
                    probeReady.countDown();
                    probeGo.await(5, TimeUnit.SECONDS);
                    if (breaker.tryAcquirePermission()) {
                        permittedCount.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(probeReady.await(5, TimeUnit.SECONDS)).isTrue();
            probeGo.countDown();
            for (Future<?> future : probeFutures) {
                future.get(5, TimeUnit.SECONDS);
            }

            assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
            assertThat(permittedCount.get()).isEqualTo(maxProbes);
            assertThat(transitionCount("open", "half_open")).isEqualTo(1.0);
            assertThat(callCount("probe_permitted")).isEqualTo(maxProbes);
            assertThat(callCount("short_circuited")).isEqualTo(threads - maxProbes);

            // 阶段 3：全部探测成功，验证 HALF_OPEN -> CLOSED 仅触发 1 次
            for (int i = 0; i < maxProbes; i++) {
                breaker.onSuccess();
            }
            assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
            assertThat(transitionCount("half_open", "closed")).isEqualTo(1.0);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsInvalidCircuitBreakerProperties() {
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 0, Duration.ofSeconds(10), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, -1, Duration.ofSeconds(10), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, null, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofMillis(99), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ZERO, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofMillis(-100), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), -2))
                .isInstanceOf(IllegalArgumentException.class);

        // 边界值合法：failureThreshold=1, openDuration=100ms, halfOpenMaxProbes=1
        RedisCircuitBreakerProperties minValid = new RedisCircuitBreakerProperties(
                true, 1, Duration.ofMillis(100), 1
        );
        assertThat(minValid.failureThreshold()).isEqualTo(1);
        assertThat(minValid.openDuration()).isEqualTo(Duration.ofMillis(100));
        assertThat(minValid.halfOpenMaxProbes()).isEqualTo(1);
    }

    private double stateGauge() {
        return meterRegistry.get(RedisCircuitBreaker.STATE_METRIC).gauge().value();
    }

    private double callCount(String outcome) {
        return meterRegistry.get(RedisCircuitBreaker.CALLS_METRIC)
                .tag(RedisCircuitBreaker.OUTCOME_TAG, outcome)
                .counter()
                .count();
    }

    private double transitionCount(String from, String to) {
        return meterRegistry.get(RedisCircuitBreaker.TRANSITIONS_METRIC)
                .tag(RedisCircuitBreaker.FROM_TAG, from)
                .tag(RedisCircuitBreaker.TO_TAG, to)
                .counter()
                .count();
    }
}
