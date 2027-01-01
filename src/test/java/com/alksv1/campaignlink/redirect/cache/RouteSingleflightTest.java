package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RouteSingleflightTest {

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
    }

    @Test
    void coalesces100ConcurrentRequestsForSameShortCodeIntoSingleLoad() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        int concurrency = 100;
        RouteSnapshot expected = sampleSnapshot("Hot00001");
        AtomicInteger loaderCalls = new AtomicInteger(0);
        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<RouteSnapshot>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    allReady.countDown();
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return singleflight.execute("Hot00001", () -> {
                        loaderCalls.incrementAndGet();
                        loaderEntered.countDown();
                        awaitLatch(releaseLoader);
                        return expected;
                    });
                }));
            }

            assertThat(allReady.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();

            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            // 等全部 99 个跟随线程均通过 putIfAbsent 进入等待路径后再放行领跑者，彻底避免竞态导致的偶发抖动
            awaitUntil(() -> requestCount("coalesced") == concurrency - 1);
            assertThat(inFlightCount()).isEqualTo(1.0);
            assertThat(loaderCalls.get()).isEqualTo(1);

            releaseLoader.countDown();

            for (Future<RouteSnapshot> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isSameAs(expected);
            }

            assertThat(loaderCalls.get()).isEqualTo(1);
            assertThat(requestCount("leader")).isEqualTo(1.0);
            assertThat(requestCount("coalesced")).isEqualTo(99.0);
            assertThat(requestCount("bypass")).isZero();
            assertThat(inFlightCount()).isZero();
        } finally {
            startGate.countDown();
            releaseLoader.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void doesNotBlockDifferentShortCodes() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshot snapshotA = sampleSnapshot("KeyA0001");
        RouteSnapshot snapshotB = sampleSnapshot("KeyB0001");
        CountDownLatch keyAEntered = new CountDownLatch(1);
        CountDownLatch releaseKeyA = new CountDownLatch(1);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RouteSnapshot> keyAFuture = executor.submit(() ->
                    singleflight.execute("KeyA0001", () -> {
                        keyAEntered.countDown();
                        awaitLatch(releaseKeyA);
                        return snapshotA;
                    })
            );

            assertThat(keyAEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(inFlightCount()).isEqualTo(1.0);

            // KeyA 仍阻塞在回源中时，KeyB 必须能够独立并发完成
            RouteSnapshot resultB = singleflight.execute("KeyB0001", () -> snapshotB);
            assertThat(resultB).isSameAs(snapshotB);
            assertThat(keyAFuture.isDone()).isFalse();
            assertThat(inFlightCount()).isEqualTo(1.0);

            releaseKeyA.countDown();
            assertThat(keyAFuture.get(5, TimeUnit.SECONDS)).isSameAs(snapshotA);
            assertThat(inFlightCount()).isZero();
            assertThat(requestCount("leader")).isEqualTo(2.0);
            assertThat(requestCount("coalesced")).isZero();
        } finally {
            releaseKeyA.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void propagatesExceptionToAllWaitersAndCleansUpInFlightEntry() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        int concurrency = 20;
        AtomicInteger loaderCalls = new AtomicInteger(0);
        CountDownLatch allReady = new CountDownLatch(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<RouteSnapshot>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() -> {
                    allReady.countDown();
                    assertThat(startGate.await(5, TimeUnit.SECONDS)).isTrue();
                    return singleflight.execute("Miss0001", () -> {
                        loaderCalls.incrementAndGet();
                        loaderEntered.countDown();
                        awaitLatch(releaseLoader);
                        throw new TrackingLinkNotFoundException("Miss0001");
                    });
                }));
            }

            assertThat(allReady.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();

            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            awaitUntil(() -> requestCount("coalesced") == concurrency - 1);
            assertThat(inFlightCount()).isEqualTo(1.0);

            releaseLoader.countDown();

            for (Future<RouteSnapshot> future : futures) {
                assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(TrackingLinkNotFoundException.class)
                        .cause()
                        .hasMessageContaining("Miss0001");
            }

            assertThat(loaderCalls.get()).isEqualTo(1);
            assertThat(inFlightCount()).isZero();
            assertThat(requestCount("leader")).isEqualTo(1.0);
            assertThat(requestCount("coalesced")).isEqualTo(19.0);

            // 失败 Future 已在 finally 清理，后续再次请求同一短码必须触发新一轮回源而非永久复用失败结果
            RouteSnapshot recovered = sampleSnapshot("Miss0001");
            RouteSnapshot secondResult = singleflight.execute("Miss0001", () -> {
                loaderCalls.incrementAndGet();
                return recovered;
            });
            assertThat(secondResult).isSameAs(recovered);
            assertThat(loaderCalls.get()).isEqualTo(2);
            assertThat(requestCount("leader")).isEqualTo(2.0);
            assertThat(inFlightCount()).isZero();
        } finally {
            startGate.countDown();
            releaseLoader.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void propagatesErrorToLeaderAndFollowerAndCleansUpInFlightEntry() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<RouteSnapshot> leaderFuture = executor.submit(() ->
                    singleflight.execute("Err00001", () -> {
                        loaderEntered.countDown();
                        awaitLatch(releaseLoader);
                        throw new AssertionError("simulated fatal error");
                    })
            );
            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<RouteSnapshot> followerFuture = executor.submit(() ->
                    singleflight.execute("Err00001", () -> sampleSnapshot("Err00001"))
            );
            awaitUntil(() -> requestCount("coalesced") == 1.0);

            releaseLoader.countDown();

            assertThatThrownBy(() -> leaderFuture.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class)
                    .cause()
                    .hasMessage("simulated fatal error");
            assertThatThrownBy(() -> followerFuture.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(AssertionError.class)
                    .cause()
                    .hasMessage("simulated fatal error");
            assertThat(inFlightCount()).isZero();
        } finally {
            releaseLoader.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void isolatesFollowerInterruptionWithoutCancellingLeaderOrOtherFollowers() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        RouteSnapshot expected = sampleSnapshot("Intr0001");
        AtomicInteger loaderCalls = new AtomicInteger(0);
        CountDownLatch loaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLoader = new CountDownLatch(1);

        AtomicReference<Throwable> interruptedError = new AtomicReference<>();
        AtomicBoolean interruptFlagPreserved = new AtomicBoolean(false);
        AtomicReference<RouteSnapshot> healthyFollowerResult = new AtomicReference<>();
        AtomicReference<Throwable> healthyFollowerError = new AtomicReference<>();

        ExecutorService leaderExecutor = Executors.newSingleThreadExecutor();
        Thread interruptedFollower = new Thread(() -> {
            try {
                singleflight.execute("Intr0001", () -> {
                    loaderCalls.incrementAndGet();
                    return expected;
                });
            } catch (Throwable throwable) {
                interruptedError.set(throwable);
                interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
            }
        }, "sf-interrupted-follower");

        Thread healthyFollower = new Thread(() -> {
            try {
                healthyFollowerResult.set(singleflight.execute("Intr0001", () -> {
                    loaderCalls.incrementAndGet();
                    return expected;
                }));
            } catch (Throwable throwable) {
                healthyFollowerError.set(throwable);
            }
        }, "sf-healthy-follower");

        try {
            Future<RouteSnapshot> leaderFuture = leaderExecutor.submit(() ->
                    singleflight.execute("Intr0001", () -> {
                        loaderCalls.incrementAndGet();
                        loaderEntered.countDown();
                        awaitLatch(releaseLoader);
                        return expected;
                    })
            );

            assertThat(loaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            interruptedFollower.start();
            healthyFollower.start();

            awaitUntil(() -> requestCount("coalesced") == 2.0
                    && interruptedFollower.getState() == Thread.State.WAITING
                    && healthyFollower.getState() == Thread.State.WAITING);

            // 仅中断其中一个跟随线程，领跑者与其余跟随线程必须不受影响
            interruptedFollower.interrupt();
            interruptedFollower.join(5_000);

            assertThat(interruptedFollower.isAlive()).isFalse();
            assertThat(interruptedError.get())
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(interruptFlagPreserved.get()).isTrue();
            assertThat(inFlightCount()).isEqualTo(1.0);
            assertThat(healthyFollower.isAlive()).isTrue();

            releaseLoader.countDown();

            assertThat(leaderFuture.get(5, TimeUnit.SECONDS)).isSameAs(expected);
            healthyFollower.join(5_000);
            assertThat(healthyFollower.isAlive()).isFalse();
            assertThat(healthyFollowerError.get()).isNull();
            assertThat(healthyFollowerResult.get()).isSameAs(expected);

            assertThat(loaderCalls.get()).isEqualTo(1);
            assertThat(requestCount("leader")).isEqualTo(1.0);
            assertThat(requestCount("coalesced")).isEqualTo(2.0);
            assertThat(inFlightCount()).isZero();
        } finally {
            releaseLoader.countDown();
            interruptedFollower.interrupt();
            healthyFollower.interrupt();
            leaderExecutor.shutdownNow();
        }
    }

    @Test
    void bypassesCoalescingWhenDisabled() throws Exception {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(false), meterRegistry);
        int concurrency = 5;
        RouteSnapshot expected = sampleSnapshot("Byps0001");
        AtomicInteger loaderCalls = new AtomicInteger(0);
        // 只有全部 5 个线程都真正并发进入 loader（未被合并阻塞），CyclicBarrier 才会放行
        CyclicBarrier allInsideLoader = new CyclicBarrier(concurrency);

        ExecutorService executor = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<RouteSnapshot>> futures = new ArrayList<>(concurrency);
            for (int i = 0; i < concurrency; i++) {
                futures.add(executor.submit(() ->
                        singleflight.execute("Byps0001", () -> {
                            loaderCalls.incrementAndGet();
                            try {
                                allInsideLoader.await(5, TimeUnit.SECONDS);
                            } catch (Exception exception) {
                                throw new IllegalStateException("Barrier failed while testing disabled bypass", exception);
                            }
                            return expected;
                        })
                ));
            }

            for (Future<RouteSnapshot> future : futures) {
                assertThat(future.get(5, TimeUnit.SECONDS)).isSameAs(expected);
            }

            assertThat(loaderCalls.get()).isEqualTo(concurrency);
            assertThat(requestCount("bypass")).isEqualTo(concurrency);
            assertThat(requestCount("leader")).isZero();
            assertThat(requestCount("coalesced")).isZero();
            assertThat(inFlightCount()).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void passesThroughNullAndBlankShortCodesWithoutUpdatingMetrics() {
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
        AtomicInteger loaderCalls = new AtomicInteger(0);
        RouteSnapshot fallback = sampleSnapshot("Fallback");

        assertThat(singleflight.execute(null, () -> {
            loaderCalls.incrementAndGet();
            return fallback;
        })).isSameAs(fallback);
        assertThat(singleflight.execute("", () -> {
            loaderCalls.incrementAndGet();
            return fallback;
        })).isSameAs(fallback);
        assertThat(singleflight.execute("   ", () -> {
            loaderCalls.incrementAndGet();
            return fallback;
        })).isSameAs(fallback);

        assertThat(loaderCalls.get()).isEqualTo(3);
        assertThat(requestCount("leader")).isZero();
        assertThat(requestCount("coalesced")).isZero();
        assertThat(requestCount("bypass")).isZero();
        assertThat(inFlightCount()).isZero();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting test latch", interruptedException);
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

    private double requestCount(String result) {
        return meterRegistry.get(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, result)
                .counter()
                .count();
    }

    private double inFlightCount() {
        return meterRegistry.get(RouteSingleflight.INFLIGHT_METRIC)
                .gauge()
                .value();
    }

    private static RouteSnapshot sampleSnapshot(String shortCode) {
        return new RouteSnapshot(
                shortCode,
                "https://example.com/landing?utm_source=wechat",
                ShortLinkStatus.ACTIVE,
                null,
                LocalDateTime.of(2026, 6, 1, 0, 0, 0),
                LocalDateTime.of(2026, 6, 30, 23, 59, 59),
                "MARKETING",
                "10"
        );
    }
}
