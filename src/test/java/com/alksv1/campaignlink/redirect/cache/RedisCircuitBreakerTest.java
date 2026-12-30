package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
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
        assertThat(breaker.currentGeneration()).isZero();
        assertThat(stateGauge()).isEqualTo(0.0);

        // 1. CLOSED 态：2 次失败未达阈值，随后 1 次成功重置连续失败计数
        RedisCircuitBreaker.Permission c1 = breaker.tryAcquirePermission();
        assertThat(c1.permitted()).isTrue();
        assertThat(c1.probe()).isFalse();
        assertThat(c1.bypass()).isFalse();
        assertThat(c1.generation()).isZero();
        breaker.onFailure(c1);

        RedisCircuitBreaker.Permission c2 = breaker.tryAcquirePermission();
        assertThat(c2.permitted()).isTrue();
        breaker.onFailure(c2);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        RedisCircuitBreaker.Permission c3 = breaker.tryAcquirePermission();
        assertThat(c3.permitted()).isTrue();
        breaker.onSuccess(c3);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        // 2. 连续 3 次失败触发 CLOSED -> OPEN（generation 0 -> 1）
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onFailure(breaker.tryAcquirePermission());
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        breaker.onFailure(breaker.tryAcquirePermission());

        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.currentGeneration()).isEqualTo(1L);
        assertThat(stateGauge()).isEqualTo(2.0);
        assertThat(transitionCount("closed", "open")).isEqualTo(1.0);

        // 3. OPEN 窗口内（未满 10s）全部短路，额外 onFailure/onSuccess 不改变 OPEN 状态
        fakeNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        assertThat(breaker.isOpen()).isTrue();
        RedisCircuitBreaker.Permission denied1 = breaker.tryAcquirePermission();
        RedisCircuitBreaker.Permission denied2 = breaker.tryAcquirePermission();
        assertThat(denied1).isEqualTo(RedisCircuitBreaker.Permission.DENIED);
        assertThat(denied2.permitted()).isFalse();
        breaker.onFailure(denied1);
        breaker.onSuccess(denied2);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("closed", "open")).isEqualTo(1.0);
        assertThat(transitionCount("open", "half_open")).isZero();
        assertThat(callCount("short_circuited")).isEqualTo(2.0);

        // 4. 满 10s 后 isOpen() 只读返回 false 且不触发状态转换或消耗探测名额；首次申请许可再触发 OPEN -> HALF_OPEN（generation 1 -> 2）
        fakeNanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("open", "half_open")).isZero();
        assertThat(callCount("probe_permitted")).isZero();

        RedisCircuitBreaker.Permission probe1 = breaker.tryAcquirePermission();
        assertThat(probe1.permitted()).isTrue();
        assertThat(probe1.probe()).isTrue();
        assertThat(probe1.bypass()).isFalse();
        assertThat(probe1.generation()).isEqualTo(2L);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(stateGauge()).isEqualTo(1.0);
        assertThat(transitionCount("open", "half_open")).isEqualTo(1.0);

        // 5. HALF_OPEN 态允许第 2 个并发探测，第 3 个起被限流短路防惊群
        RedisCircuitBreaker.Permission probe2 = breaker.tryAcquirePermission();
        assertThat(probe2.permitted()).isTrue();
        assertThat(probe2.probe()).isTrue();
        assertThat(probe2.generation()).isEqualTo(2L);
        assertThat(breaker.tryAcquirePermission().permitted()).isFalse();
        assertThat(breaker.inFlightProbes()).isEqualTo(2);
        assertThat(callCount("probe_permitted")).isEqualTo(2.0);
        assertThat(callCount("short_circuited")).isEqualTo(3.0);

        // 6. 第 1 个探测成功，仍有 1 个探测在途，新请求继续短路且保持 HALF_OPEN
        breaker.onSuccess(probe1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isEqualTo(1);
        assertThat(breaker.tryAcquirePermission().permitted()).isFalse();
        assertThat(callCount("short_circuited")).isEqualTo(4.0);

        // 7. 第 2 个探测成功，达到 halfOpenMaxProbes=2，恢复 CLOSED（generation 2 -> 3）
        breaker.onSuccess(probe2);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.currentGeneration()).isEqualTo(3L);
        assertThat(breaker.inFlightProbes()).isZero();
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(stateGauge()).isEqualTo(0.0);
        assertThat(transitionCount("half_open", "closed")).isEqualTo(1.0);

        // 8. 恢复 CLOSED 后正常放行并携带新代次 3
        RedisCircuitBreaker.Permission recovered = breaker.tryAcquirePermission();
        assertThat(recovered.permitted()).isTrue();
        assertThat(recovered.probe()).isFalse();
        assertThat(recovered.generation()).isEqualTo(3L);
        assertThat(callCount("permitted")).isEqualTo(7.0);
    }

    @Test
    void reopensWithRefreshedOpenDurationWhenHalfOpenProbeFails() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // 触发 CLOSED -> OPEN（t = 1s, generation = 1）
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onFailure(breaker.tryAcquirePermission());
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // 推进 5s（t = 6s），进入 HALF_OPEN（generation = 2）并放行 2 个探测
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());
        RedisCircuitBreaker.Permission probe1 = breaker.tryAcquirePermission();
        RedisCircuitBreaker.Permission probe2 = breaker.tryAcquirePermission();
        assertThat(probe1.permitted()).isTrue();
        assertThat(probe1.probe()).isTrue();
        assertThat(probe2.permitted()).isTrue();
        assertThat(probe2.probe()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        // 2s 后（t = 8s）探测失败，触发 HALF_OPEN -> OPEN（generation = 3）并以 t = 8s 刷新计时起点
        fakeNanos.addAndGet(Duration.ofSeconds(2).toNanos());
        breaker.onFailure(probe1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.currentGeneration()).isEqualTo(3L);
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);

        // 迟到的第 2 个探测回调不得干扰新的 OPEN 状态
        breaker.onSuccess(probe2);
        breaker.onFailure(probe2);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);

        // t = 12s（距 t = 8s 仅 4s < 5s）：仍处于 OPEN 短路
        fakeNanos.addAndGet(Duration.ofSeconds(4).toNanos());
        assertThat(breaker.tryAcquirePermission().permitted()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // t = 13s（距 t = 8s 满 5s）：再次进入 HALF_OPEN（generation = 4）
        fakeNanos.addAndGet(Duration.ofSeconds(1).toNanos());
        RedisCircuitBreaker.Permission nextProbe = breaker.tryAcquirePermission();
        assertThat(nextProbe.permitted()).isTrue();
        assertThat(nextProbe.probe()).isTrue();
        assertThat(nextProbe.generation()).isEqualTo(4L);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(transitionCount("open", "half_open")).isEqualTo(2.0);
    }

    @Test
    void ignoresLateClosedSuccessDuringHalfOpenWithoutCorruptingProbeAccounting() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // 1. CLOSED 态获取在途许可 p1（generation = 0）
        RedisCircuitBreaker.Permission p1 = breaker.tryAcquirePermission();
        assertThat(p1.permitted()).isTrue();
        assertThat(p1.probe()).isFalse();
        assertThat(p1.generation()).isZero();

        // 2. 其他请求连续失败触发 CLOSED -> OPEN（generation = 1）
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onFailure(breaker.tryAcquirePermission());
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // 3. 冷却期满进入 HALF_OPEN（generation = 2）并放行真实探测 probe1
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());
        RedisCircuitBreaker.Permission probe1 = breaker.tryAcquirePermission();
        assertThat(probe1.permitted()).isTrue();
        assertThat(probe1.probe()).isTrue();
        assertThat(probe1.generation()).isEqualTo(2L);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();

        // 4. 旧 CLOSED 请求 p1 迟到调用 onSuccess(p1)：必须完全忽略，严禁扣减 inFlightProbes 或提前闭合
        breaker.onSuccess(p1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(transitionCount("half_open", "closed")).isZero();
        // 因为 inFlightProbes 仍为 1 且 halfOpenMaxProbes=1，新请求必须继续被短路
        assertThat(breaker.tryAcquirePermission().permitted()).isFalse();

        // 5. 真实探测 probe1 失败：正确重新打开为 OPEN（generation = 3）
        breaker.onFailure(probe1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.currentGeneration()).isEqualTo(3L);
        assertThat(breaker.inFlightProbes()).isZero();
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);
    }

    @Test
    void ignoresLateClosedFailureDuringHalfOpenSoActiveProbeCanCloseCleanly() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // 1. CLOSED 态获取在途许可 p1（generation = 0）
        RedisCircuitBreaker.Permission p1 = breaker.tryAcquirePermission();
        assertThat(p1.permitted()).isTrue();
        assertThat(p1.probe()).isFalse();

        // 2. 触发 CLOSED -> OPEN（generation = 1），再推进冷却窗口进入 HALF_OPEN（generation = 2）
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onFailure(breaker.tryAcquirePermission());
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());

        RedisCircuitBreaker.Permission probe1 = breaker.tryAcquirePermission();
        assertThat(probe1.permitted()).isTrue();
        assertThat(probe1.probe()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        // 3. 旧 CLOSED 请求 p1 迟到调用 onFailure(p1)：不得中止在途探测或过早重开
        breaker.onFailure(p1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(transitionCount("half_open", "open")).isZero();

        // 4. 真实探测 probe1 成功：顺利闭合为 CLOSED（generation = 3）
        breaker.onSuccess(probe1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.currentGeneration()).isEqualTo(3L);
        assertThat(transitionCount("half_open", "closed")).isEqualTo(1.0);
    }

    @Test
    void ignoresLateHalfOpenProbeCallbacksAcrossSubsequentOpenHalfOpenAndClosedGenerations() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // 1. CLOSED(0) -> OPEN(1) -> HALF_OPEN(2)，放行两个探测 staleProbe 与 failingProbe
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onFailure(breaker.tryAcquirePermission());
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());

        RedisCircuitBreaker.Permission failingProbe = breaker.tryAcquirePermission();
        RedisCircuitBreaker.Permission staleProbe = breaker.tryAcquirePermission();
        assertThat(staleProbe.generation()).isEqualTo(2L);
        assertThat(staleProbe.probe()).isTrue();

        // 2. failingProbe 失败触发 HALF_OPEN(2) -> OPEN(3)
        breaker.onFailure(failingProbe);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.currentGeneration()).isEqualTo(3L);

        // 3. 冷却后进入下一轮 HALF_OPEN(4)，放行新探测 freshProbe1
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());
        RedisCircuitBreaker.Permission freshProbe1 = breaker.tryAcquirePermission();
        assertThat(freshProbe1.generation()).isEqualTo(4L);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();

        // 4. 上一轮 HALF_OPEN(2) 的 staleProbe 迟到回调（成功与失败）均不得影响本轮 HALF_OPEN(4)
        breaker.onSuccess(staleProbe);
        breaker.onFailure(staleProbe);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.currentGeneration()).isEqualTo(4L);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);
        assertThat(transitionCount("half_open", "closed")).isZero();

        // 5. 本轮两个新探测全部成功 -> 恢复 CLOSED(5)
        RedisCircuitBreaker.Permission freshProbe2 = breaker.tryAcquirePermission();
        assertThat(freshProbe2.generation()).isEqualTo(4L);
        breaker.onSuccess(freshProbe1);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        breaker.onSuccess(freshProbe2);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.currentGeneration()).isEqualTo(5L);

        // 6. 在新 CLOSED(5) 下先制造 1 次真实失败，再投递旧代次回调（旧 CLOSED(0) 成功 / 旧 HALF_OPEN(2) 失败）：
        //    旧成功不得清空当前代次的失败计数，旧失败也不得使当前代次提前熔断
        RedisCircuitBreaker.Permission staleClosed0 = RedisCircuitBreaker.Permission.closed(0L);
        breaker.onFailure(breaker.tryAcquirePermission());
        breaker.onSuccess(staleClosed0);
        breaker.onFailure(staleProbe);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        // 再发生 1 次新代次真实失败应刚好达到 failureThreshold=2 触发打开（证明 staleClosed0 没有误清连续失败计数）
        breaker.onFailure(breaker.tryAcquirePermission());
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("closed", "open")).isEqualTo(2.0);
    }

    @Test
    void treatsNullDeniedBypassAndRoleMismatchedPermissionsAsSafeNoOps() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 1, Duration.ofSeconds(5), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, fakeNanos::get);

        // CLOSED(0) 下：null / DENIED / BYPASS / 错配 probe 角色均为空操作
        breaker.onSuccess(null);
        breaker.onFailure(null);
        breaker.onSuccess(RedisCircuitBreaker.Permission.DENIED);
        breaker.onFailure(RedisCircuitBreaker.Permission.DENIED);
        breaker.onSuccess(RedisCircuitBreaker.Permission.BYPASS);
        breaker.onFailure(RedisCircuitBreaker.Permission.BYPASS);
        breaker.onSuccess(RedisCircuitBreaker.Permission.probe(0L));
        breaker.onFailure(RedisCircuitBreaker.Permission.probe(0L));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(transitionCount("closed", "open")).isZero();

        // 触发 CLOSED(0) -> OPEN(1) -> HALF_OPEN(2)
        breaker.onFailure(breaker.tryAcquirePermission());
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        fakeNanos.addAndGet(Duration.ofSeconds(5).toNanos());
        RedisCircuitBreaker.Permission realProbe = breaker.tryAcquirePermission();
        assertThat(realProbe.generation()).isEqualTo(2L);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        // HALF_OPEN(2) 下：null / DENIED / BYPASS / 同代次非 probe 令牌均为空操作
        breaker.onSuccess(null);
        breaker.onFailure(null);
        breaker.onSuccess(RedisCircuitBreaker.Permission.DENIED);
        breaker.onFailure(RedisCircuitBreaker.Permission.DENIED);
        breaker.onSuccess(RedisCircuitBreaker.Permission.BYPASS);
        breaker.onFailure(RedisCircuitBreaker.Permission.BYPASS);
        breaker.onSuccess(RedisCircuitBreaker.Permission.closed(2L));
        breaker.onFailure(RedisCircuitBreaker.Permission.closed(2L));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(breaker.inFlightProbes()).isEqualTo(1);
        assertThat(breaker.halfOpenSuccesses()).isZero();

        // 真实探测成功仍能正常闭合
        breaker.onSuccess(realProbe);
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
    }

    @Test
    void bypassesCircuitBreakerCompletelyWhenDisabled() {
        RedisCircuitBreakerProperties disabledProps = new RedisCircuitBreakerProperties(
                false, 1, Duration.ofSeconds(10), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(disabledProps, meterRegistry, fakeNanos::get);

        assertThat(breaker.isEnabled()).isFalse();
        for (int i = 0; i < 10; i++) {
            RedisCircuitBreaker.Permission permission = breaker.tryAcquirePermission();
            assertThat(permission).isEqualTo(RedisCircuitBreaker.Permission.BYPASS);
            assertThat(permission.permitted()).isTrue();
            assertThat(permission.bypass()).isTrue();
            assertThat(permission.probe()).isFalse();
            breaker.onFailure(permission);
        }
        breaker.onSuccess(RedisCircuitBreaker.Permission.BYPASS);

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

        // 预先在 CLOSED(0) 获取一个在途许可，后续在 HALF_OPEN 并发阶段延迟回调以验证代次隔离
        RedisCircuitBreaker.Permission staleClosedPermission = breaker.tryAcquirePermission();

        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            // 阶段 1：32 线程并发获取许可并上报失败，验证 CLOSED -> OPEN 仅触发 1 次
            CountDownLatch failReady = new CountDownLatch(threads);
            CountDownLatch failGo = new CountDownLatch(1);
            List<Future<?>> failFutures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                failFutures.add(executor.submit(() -> {
                    RedisCircuitBreaker.Permission permission = breaker.tryAcquirePermission();
                    failReady.countDown();
                    failGo.await(5, TimeUnit.SECONDS);
                    breaker.onFailure(permission);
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
            ConcurrentLinkedQueue<RedisCircuitBreaker.Permission> probePermissions = new ConcurrentLinkedQueue<>();
            List<Future<?>> probeFutures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                probeFutures.add(executor.submit(() -> {
                    probeReady.countDown();
                    probeGo.await(5, TimeUnit.SECONDS);
                    RedisCircuitBreaker.Permission permission = breaker.tryAcquirePermission();
                    if (permission.permitted()) {
                        permittedCount.incrementAndGet();
                        probePermissions.add(permission);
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
            assertThat(probePermissions).hasSize(maxProbes);
            assertThat(probePermissions).allSatisfy(permission -> {
                assertThat(permission.permitted()).isTrue();
                assertThat(permission.probe()).isTrue();
                assertThat(permission.generation()).isEqualTo(2L);
            });
            assertThat(transitionCount("open", "half_open")).isEqualTo(1.0);
            assertThat(callCount("probe_permitted")).isEqualTo(maxProbes);
            assertThat(callCount("short_circuited")).isEqualTo(threads - maxProbes);

            // 阶段 3：旧 CLOSED(0) 许可在 HALF_OPEN 期间迟到回调不得污染探测计数，只有真实探测成功才会闭合
            breaker.onSuccess(staleClosedPermission);
            breaker.onFailure(staleClosedPermission);
            assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
            assertThat(breaker.inFlightProbes()).isEqualTo(maxProbes);
            assertThat(breaker.halfOpenSuccesses()).isZero();

            for (RedisCircuitBreaker.Permission probePermission : probePermissions) {
                breaker.onSuccess(probePermission);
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
