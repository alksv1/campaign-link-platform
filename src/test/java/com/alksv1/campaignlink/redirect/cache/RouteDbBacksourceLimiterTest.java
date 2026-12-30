package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouteDbBacksourceLimiterTest {

    @Test
    void enforcesMaxConcurrentCapDeterministicallyWithLatches() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 2, Duration.ZERO, 2),
                meterRegistry
        );

        CountDownLatch twoEntered = new CountDownLatch(2);
        CountDownLatch releaseHolders = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> holder1 = executor.submit(() -> limiter.execute("Cap00001", () -> {
                twoEntered.countDown();
                awaitLatch(releaseHolders);
                return "ok-1";
            }));
            Future<String> holder2 = executor.submit(() -> limiter.execute("Cap00002", () -> {
                twoEntered.countDown();
                awaitLatch(releaseHolders);
                return "ok-2";
            }));

            assertThat(twoEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(limiter.inFlight()).isEqualTo(2);
            assertThat(limiter.availablePermits()).isZero();
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isEqualTo(2.0);
            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(2.0);

            AtomicBoolean thirdLoaderCalled = new AtomicBoolean(false);
            assertThatThrownBy(() -> limiter.execute("Cap00003", () -> {
                thirdLoaderCalled.set(true);
                return "should-not-run";
            }))
                    .isInstanceOf(RouteBacksourceOverloadedException.class)
                    .satisfies(ex -> {
                        RouteBacksourceOverloadedException overloaded = (RouteBacksourceOverloadedException) ex;
                        assertThat(overloaded.getCode()).isEqualTo(RouteBacksourceOverloadedException.ERROR_CODE);
                        assertThat(overloaded.getShortCode()).isEqualTo("Cap00003");
                        assertThat(overloaded.getRetryAfterSeconds()).isEqualTo(2);
                    });
            assertThat(thirdLoaderCalled).isFalse();
            assertThat(counterCount(meterRegistry, "rejected")).isEqualTo(1.0);
            assertThat(limiter.inFlight()).isEqualTo(2);
            assertThat(limiter.availablePermits()).isZero();

            releaseHolders.countDown();
            assertThat(holder1.get(5, TimeUnit.SECONDS)).isEqualTo("ok-1");
            assertThat(holder2.get(5, TimeUnit.SECONDS)).isEqualTo("ok-2");

            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(2);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();

            assertThat(limiter.execute("Cap00004", () -> "ok-4")).isEqualTo("ok-4");
            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(3.0);
            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(2);
        } finally {
            releaseHolders.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void failsFastImmediatelyWhenAcquireTimeoutIsZero() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );

        Optional<RouteDbBacksourceLimiter.Permit> held = limiter.tryAcquire("Fast0001");
        assertThat(held).isPresent();
        try (RouteDbBacksourceLimiter.Permit ignored = held.get()) {
            assertThat(limiter.inFlight()).isEqualTo(1);
            assertThat(limiter.availablePermits()).isZero();

            assertThat(limiter.tryAcquire("Fast0002")).isEmpty();
            assertThatThrownBy(() -> limiter.execute(() -> "rejected"))
                    .isInstanceOf(RouteBacksourceOverloadedException.class)
                    .satisfies(ex -> assertThat(((RouteBacksourceOverloadedException) ex).getRetryAfterSeconds()).isEqualTo(1));

            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(1.0);
            assertThat(counterCount(meterRegistry, "rejected")).isEqualTo(2.0);
        }

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(limiter.execute(() -> "recovered")).isEqualTo("recovered");
        assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(2.0);
    }

    @Test
    void acquiresPermitWithinPositiveTimeoutWhenCapacityFreesUp() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofSeconds(2), 1),
                meterRegistry
        );

        RouteDbBacksourceLimiter.Permit held = limiter.tryAcquire("Hold0001").orElseThrow();
        AtomicReference<Thread> waiterThread = new AtomicReference<>();
        CountDownLatch waiterStarted = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> waiter = executor.submit(() -> {
                waiterThread.set(Thread.currentThread());
                waiterStarted.countDown();
                return limiter.execute("Wait0001", () -> "acquired-after-wait");
            });

            assertThat(waiterStarted.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> waiterThread.get() != null
                    && waiterThread.get().getState() == Thread.State.TIMED_WAITING);

            held.close();

            assertThat(waiter.get(5, TimeUnit.SECONDS)).isEqualTo("acquired-after-wait");
            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(1);
            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(2.0);
            assertThat(counterCount(meterRegistry, "rejected")).isZero();
        } finally {
            held.close();
            executor.shutdownNow();
        }
    }

    @Test
    void rejectsWhenPositiveAcquireTimeoutExpires() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(20), 3),
                meterRegistry
        );

        try (RouteDbBacksourceLimiter.Permit ignored = limiter.tryAcquire("Busy0001").orElseThrow()) {
            assertThatThrownBy(() -> limiter.execute("Timeout1", () -> "never-executed"))
                    .isInstanceOf(RouteBacksourceOverloadedException.class)
                    .satisfies(ex -> {
                        RouteBacksourceOverloadedException overloaded = (RouteBacksourceOverloadedException) ex;
                        assertThat(overloaded.getShortCode()).isEqualTo("Timeout1");
                        assertThat(overloaded.getRetryAfterSeconds()).isEqualTo(3);
                    });

            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(1.0);
            assertThat(counterCount(meterRegistry, "rejected")).isEqualTo(1.0);
            assertThat(counterCount(meterRegistry, "interrupted")).isZero();
            assertThat(limiter.inFlight()).isEqualTo(1);
            assertThat(limiter.availablePermits()).isZero();
        }

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void restoresInterruptFlagAndRecordsInterruptedWithoutReleasingPermit() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofSeconds(5), 1),
                meterRegistry
        );

        RouteDbBacksourceLimiter.Permit held = limiter.tryAcquire("HoldInt1").orElseThrow();
        AtomicReference<Thread> waiterThread = new AtomicReference<>();
        CountDownLatch waiterStarted = new CountDownLatch(1);
        AtomicBoolean interruptRestored = new AtomicBoolean(false);
        AtomicBoolean overloadedThrown = new AtomicBoolean(false);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> waiter = executor.submit(() -> {
                waiterThread.set(Thread.currentThread());
                waiterStarted.countDown();
                try {
                    limiter.execute("Int00001", () -> "never-runs");
                } catch (RouteBacksourceOverloadedException expected) {
                    overloadedThrown.set(true);
                    interruptRestored.set(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
            });

            assertThat(waiterStarted.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> waiterThread.get() != null
                    && waiterThread.get().getState() == Thread.State.TIMED_WAITING);

            waiterThread.get().interrupt();
            waiter.get(5, TimeUnit.SECONDS);

            assertThat(overloadedThrown).isTrue();
            assertThat(interruptRestored).isTrue();
            assertThat(counterCount(meterRegistry, "interrupted")).isEqualTo(1.0);
            assertThat(counterCount(meterRegistry, "rejected")).isZero();
            // 绝不能因中断误释放持有者的信号量许可
            assertThat(limiter.inFlight()).isEqualTo(1);
            assertThat(limiter.availablePermits()).isZero();
        } finally {
            held.close();
            executor.shutdownNow();
        }

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void acquiresFreePermitImmediatelyForPreInterruptedThreadWhilePreservingInterruptFlag() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(20), 1),
                meterRegistry
        );

        AtomicBoolean interruptedInsideLoader = new AtomicBoolean(false);
        Thread.currentThread().interrupt();
        try {
            String result = limiter.execute("PreInt01", () -> {
                interruptedInsideLoader.set(Thread.currentThread().isInterrupted());
                assertThat(limiter.inFlight()).isEqualTo(1);
                assertThat(limiter.availablePermits()).isZero();
                return "acquired-while-interrupted";
            });

            assertThat(result).isEqualTo("acquired-while-interrupted");
            assertThat(interruptedInsideLoader).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(1);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();
            assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(1.0);
            assertThat(counterCount(meterRegistry, "interrupted")).isZero();
            assertThat(counterCount(meterRegistry, "rejected")).isZero();
        } finally {
            // 清理测试线程中断标记，避免污染同一线程执行的后续测试用例
            Thread.interrupted();
        }
    }

    @Test
    void failsFastAndPreservesInterruptFlagWhenPreInterruptedThreadFindsZeroAvailablePermits() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofSeconds(5), 2),
                meterRegistry
        );

        AtomicBoolean loaderCalled = new AtomicBoolean(false);
        try (RouteDbBacksourceLimiter.Permit ignored = limiter.tryAcquire("HoldPre1").orElseThrow()) {
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> limiter.execute("PreInt02", () -> {
                    loaderCalled.set(true);
                    return "never-runs";
                }))
                        .isInstanceOf(RouteBacksourceOverloadedException.class)
                        .satisfies(ex -> {
                            RouteBacksourceOverloadedException overloaded = (RouteBacksourceOverloadedException) ex;
                            assertThat(overloaded.getShortCode()).isEqualTo("PreInt02");
                            assertThat(overloaded.getRetryAfterSeconds()).isEqualTo(2);
                        });

                assertThat(loaderCalled).isFalse();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(1.0);
                assertThat(counterCount(meterRegistry, "interrupted")).isEqualTo(1.0);
                assertThat(counterCount(meterRegistry, "rejected")).isZero();
                // 绝不能误释放由其他调用持有的信号量许可
                assertThat(limiter.inFlight()).isEqualTo(1);
                assertThat(limiter.availablePermits()).isZero();
            } finally {
                // 清理测试线程中断标记，避免污染同一线程执行的后续测试用例
                Thread.interrupted();
            }
        }

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void releasesPermitAndResetsInFlightWhenLoaderThrowsException() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );

        assertThatThrownBy(() -> limiter.execute("Err00001", () -> {
            assertThat(limiter.inFlight()).isEqualTo(1);
            assertThat(limiter.availablePermits()).isZero();
            throw new IllegalStateException("simulated DB failure");
        }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated DB failure");

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();
        assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(1.0);

        // 异常后许可已完整归还，后续请求可正常获取并成功执行
        assertThat(limiter.execute("Err00002", () -> "ok")).isEqualTo("ok");
        assertThat(counterCount(meterRegistry, "acquired")).isEqualTo(2.0);
        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
    }

    @Test
    void guardsAgainstDoubleReleaseAndPreventsSemaphorePermitInflation() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ZERO, 1),
                meterRegistry
        );

        RouteDbBacksourceLimiter.Permit permit = limiter.tryAcquire("Idemp001").orElseThrow();
        assertThat(limiter.inFlight()).isEqualTo(1);
        assertThat(limiter.availablePermits()).isZero();

        permit.close();
        permit.close();
        permit.close();

        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();

        // 再次占用 1 个许可后应立即归零，证明未发生信号量许可膨胀
        try (RouteDbBacksourceLimiter.Permit reacquired = limiter.tryAcquire("Idemp002").orElseThrow()) {
            assertThat(limiter.availablePermits()).isZero();
            assertThat(limiter.tryAcquire("Idemp003")).isEmpty();
        }
        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(limiter.inFlight()).isZero();
    }

    @Test
    void bypassesSemaphoreCompletelyWhenDisabled() throws Exception {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(false, 1, Duration.ZERO, 1),
                meterRegistry
        );

        assertThat(limiter.isEnabled()).isFalse();
        assertThat(limiter.maxConcurrent()).isEqualTo(1);
        assertThat(limiter.retryAfterSeconds()).isEqualTo(1);

        CountDownLatch threeEntered = new CountDownLatch(3);
        CountDownLatch releaseAll = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            Future<String> f1 = executor.submit(() -> limiter.execute("Byp00001", () -> {
                threeEntered.countDown();
                awaitLatch(releaseAll);
                return "1";
            }));
            Future<String> f2 = executor.submit(() -> limiter.execute("Byp00002", () -> {
                threeEntered.countDown();
                awaitLatch(releaseAll);
                return "2";
            }));
            Future<String> f3 = executor.submit(() -> limiter.execute("Byp00003", () -> {
                threeEntered.countDown();
                awaitLatch(releaseAll);
                return "3";
            }));

            assertThat(threeEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(1);
            assertThat(meterRegistry.get(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();

            releaseAll.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS)).isEqualTo("1");
            assertThat(f2.get(5, TimeUnit.SECONDS)).isEqualTo("2");
            assertThat(f3.get(5, TimeUnit.SECONDS)).isEqualTo("3");
        } finally {
            releaseAll.countDown();
            executor.shutdownNow();
        }

        RouteDbBacksourceLimiter.Permit noop = limiter.tryAcquire().orElseThrow();
        noop.close();
        noop.close();

        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(limiter.inFlight()).isZero();
        assertThat(counterCount(meterRegistry, "bypass")).isEqualTo(4.0);
        assertThat(counterCount(meterRegistry, "acquired")).isZero();
        assertThat(counterCount(meterRegistry, "rejected")).isZero();
        assertThat(counterCount(meterRegistry, "interrupted")).isZero();
    }

    @Test
    void validatesPropertyAndExceptionInvariants() {
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 0, Duration.ofMillis(20), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxConcurrent");
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 20, null, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("acquireTimeout");
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(-1), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("acquireTimeout");
        assertThatThrownBy(() -> new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retryAfterSeconds");

        assertThatThrownBy(() -> new RouteBacksourceOverloadedException("Code1", 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retryAfterSeconds");

        RouteBacksourceOverloadedException blankMessageException =
                new RouteBacksourceOverloadedException("Code1", 2, "   ");
        assertThat(blankMessageException.getMessage()).isEqualTo(RouteBacksourceOverloadedException.DEFAULT_MESSAGE);
        assertThat(blankMessageException.getCode()).isEqualTo(RouteBacksourceOverloadedException.ERROR_CODE);
        assertThat(blankMessageException.getShortCode()).isEqualTo("Code1");
        assertThat(blankMessageException.getRetryAfterSeconds()).isEqualTo(2);

        RouteBacksourceOverloadedException nullMessageException =
                new RouteBacksourceOverloadedException("Code2", 3, null);
        assertThat(nullMessageException.getMessage()).isEqualTo(RouteBacksourceOverloadedException.DEFAULT_MESSAGE);
        assertThat(nullMessageException.getShortCode()).isEqualTo("Code2");
        assertThat(nullMessageException.getRetryAfterSeconds()).isEqualTo(3);
    }

    private static double counterCount(SimpleMeterRegistry meterRegistry, String result) {
        return meterRegistry.get(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                .tag(RouteDbBacksourceLimiter.RESULT_TAG, result)
                .counter()
                .count();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while awaiting test latch", interruptedException);
        }
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadlineNanos) {
                throw new AssertionError("Timed out waiting for concurrent test condition");
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
        }
    }
}
