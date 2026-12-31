package com.alksv1.campaignlink.hotkey;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.impl.HeavyKeeperHotkeyDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HeavyKeeperHotkeyDetectorTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-15T08:00:00Z");

    @Test
    void processesConcurrentMultiThreadedSamplesAccuratelyAndExposesTopKAndEstimateCount() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 1024, 10, 1.08, Duration.ofSeconds(60), 16384, 1, Duration.ofSeconds(2)
        );

        int threads = 8;
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock, 12345L)) {
            detector.start();

            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        startGate.await(3, TimeUnit.SECONDS);
                        for (int i = 0; i < 150; i++) {
                            detector.recordAccess("HotAlpha");
                        }
                        for (int i = 0; i < 80; i++) {
                            detector.recordAccess("HotBeta");
                        }
                        for (int i = 0; i < 30; i++) {
                            detector.recordAccess("HotGamma");
                        }
                        detector.recordAccess("Cold-" + tid);
                    } catch (InterruptedException interruptedException) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneGate.countDown();
                    }
                });
            }

            startGate.countDown();
            assertThat(doneGate.await(5, TimeUnit.SECONDS)).isTrue();
            detector.flushNow();

            List<HotkeyEntry> topAll = detector.topK();
            assertThat(topAll).hasSize(10);
            assertThat(topAll.get(0)).isEqualTo(new HotkeyEntry("HotAlpha", 1200L));
            assertThat(topAll.get(1)).isEqualTo(new HotkeyEntry("HotBeta", 640L));
            assertThat(topAll.get(2)).isEqualTo(new HotkeyEntry("HotGamma", 240L));

            assertThat(detector.topK(2)).containsExactly(
                    new HotkeyEntry("HotAlpha", 1200L),
                    new HotkeyEntry("HotBeta", 640L)
            );
            assertThat(detector.topK(0)).isEmpty();
            assertThat(detector.topK(100)).isEqualTo(topAll);
            assertThatThrownBy(() -> detector.topK(-1)).isInstanceOf(IllegalArgumentException.class);

            assertThat(detector.estimateCount("HotAlpha")).isEqualTo(1200L);
            assertThat(detector.estimateCount("HotBeta")).isEqualTo(640L);
            assertThat(detector.estimateCount("NonExistent")).isZero();
            assertThat(detector.estimateCount(null)).isZero();
            assertThat(detector.estimateCount("  ")).isZero();

            assertThat(registry.get(HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC).gauge().value()).isEqualTo(10.0);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC).gauge().value()).isEqualTo(1200.0);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC).gauge().value()).isZero();
            assertThat(sampleCounter(registry, "enqueued")).isEqualTo(threads * (150 + 80 + 30 + 1));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void dropsOverflowNonBlockinglyWhenSampleQueueIsFull() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 10, 1.08, Duration.ofSeconds(60), 256, 1, Duration.ofSeconds(2)
        );

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock)) {
            assertThat(detector.queueCapacity()).isEqualTo(256);

            // 启动工作线程前将有界队列灌满，再继续写入 50 条溢出样本验证零阻塞丢弃
            long startNanos = System.nanoTime();
            for (int i = 0; i < 306; i++) {
                detector.recordAccess("BurstKey");
            }
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(elapsedMillis).isLessThan(200L);
            assertThat(detector.queueSize()).isEqualTo(256);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.QUEUE_SIZE_METRIC).gauge().value()).isEqualTo(256.0);
            assertThat(sampleCounter(registry, "enqueued")).isEqualTo(256.0);
            assertThat(sampleCounter(registry, "dropped_queue_full")).isEqualTo(50.0);

            // 启动后应顺利排空已入队的 256 条样本
            detector.start();
            detector.flushNow();
            assertThat(detector.queueSize()).isZero();
            assertThat(detector.estimateCount("BurstKey")).isEqualTo(256L);
        }
    }

    @Test
    void appliesStrideSamplingAndWeightsSampledEntriesBySampleRate() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 10, 1.08, Duration.ofSeconds(60), 1024, 5, Duration.ofSeconds(2)
        );

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock)) {
            detector.start();

            for (int i = 0; i < 100; i++) {
                detector.recordAccess("SampledHot");
            }
            detector.flushNow();

            assertThat(sampleCounter(registry, "enqueued")).isEqualTo(20.0);
            assertThat(sampleCounter(registry, "skipped_sampling")).isEqualTo(80.0);
            assertThat(detector.estimateCount("SampledHot")).isEqualTo(100L);
            assertThat(detector.topK()).containsExactly(new HotkeyEntry("SampledHot", 100L));
        }
    }

    @Test
    void triggersDeterministicHalfLifeDecayViaMutableClockOnFlushWithoutSleeping() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 10, 1.08, Duration.ofSeconds(10), 1024, 1, Duration.ofSeconds(2)
        );

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock)) {
            detector.start();

            for (int i = 0; i < 200; i++) {
                detector.recordAccess("AgingHot");
            }
            detector.flushNow();
            assertThat(detector.estimateCount("AgingHot")).isEqualTo(200L);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter().count()).isZero();

            // 未满半衰期周期不触发衰减
            clock.advance(Duration.ofSeconds(9));
            detector.flushNow();
            assertThat(detector.estimateCount("AgingHot")).isEqualTo(200L);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter().count()).isZero();

            // 跨越 1 个完整半衰期周期（累计 10s）：计数减半 200 -> 100，decay 计数器 +1
            clock.advance(Duration.ofSeconds(1));
            detector.flushNow();
            assertThat(detector.estimateCount("AgingHot")).isEqualTo(100L);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter().count()).isEqualTo(1.0);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC).gauge().value()).isEqualTo(100.0);

            // 一次跨越 2 个半衰期周期（20s）：计数连续减半 100 -> 50 -> 25，decay 计数器累计 3
            clock.advance(Duration.ofSeconds(20));
            detector.flushNow();
            assertThat(detector.estimateCount("AgingHot")).isEqualTo(25L);
            assertThat(registry.get(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter().count()).isEqualTo(3.0);

            // 新热点出现并反超旧热点
            for (int i = 0; i < 60; i++) {
                detector.recordAccess("FreshHot");
            }
            detector.flushNow();
            assertThat(detector.topK()).containsExactly(
                    new HotkeyEntry("FreshHot", 60L),
                    new HotkeyEntry("AgingHot", 25L)
            );

            // 模拟时钟回拨场景不会破坏后续正常衰减
            clock.advance(Duration.ofSeconds(-5));
            detector.flushNow();
            assertThat(registry.get(HeavyKeeperHotkeyDetector.DECAYS_METRIC).counter().count()).isEqualTo(3.0);

            // 跨越多个半衰期直至所有热点衰减归零，快照平滑回到空态
            clock.advance(Duration.ofSeconds(100));
            detector.flushNow();
            assertThat(detector.topK()).isEmpty();
            assertThat(detector.estimateCount("FreshHot")).isZero();
            assertThat(registry.get(HeavyKeeperHotkeyDetector.TRACKED_COUNT_METRIC).gauge().value()).isZero();
            assertThat(registry.get(HeavyKeeperHotkeyDetector.TOP1_COUNT_METRIC).gauge().value()).isZero();
        }
    }

    @Test
    void doesNotSpawnWorkerThreadAndReturnsEmptyWhenDisabled() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                false, 4, 256, 10, 1.08, Duration.ofSeconds(10), 256, 1, Duration.ofSeconds(2)
        );

        try (HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock)) {
            detector.start();
            assertThat(detector.isRunning()).isFalse();

            detector.recordAccess("IgnoredKey");
            detector.flushNow();

            assertThat(detector.topK()).isEmpty();
            assertThat(detector.topK(5)).isEmpty();
            assertThat(detector.estimateCount("IgnoredKey")).isZero();
            assertThat(detector.queueSize()).isZero();
            assertThat(sampleCounter(registry, "enqueued")).isZero();
            assertThat(sampleCounter(registry, "dropped_shutdown")).isZero();
        }
    }

    @Test
    void supportsIdempotentLifecycleDrainsOnStopAndCountsPostShutdownDrops() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = new MutableClock(FIXED_INSTANT);
        HotkeyProperties props = new HotkeyProperties(
                true, 4, 256, 10, 1.08, Duration.ofSeconds(60), 1024, 1, Duration.ofSeconds(2)
        );

        HeavyKeeperHotkeyDetector detector = new HeavyKeeperHotkeyDetector(props, registry, clock);
        assertThat(detector.getPhase()).isEqualTo(-50);
        assertThat(detector.isRunning()).isFalse();

        detector.start();
        detector.start(); // 幂等重复启动
        assertThat(detector.isRunning()).isTrue();

        // 空白输入直接忽略，不计入任何指标
        detector.recordAccess(null);
        detector.recordAccess("");
        detector.recordAccess("   ");

        for (int i = 0; i < 40; i++) {
            detector.recordAccess("GracefulKey");
        }

        // 不显式调用 flushNow，直接 stop() 应排空全部已入队样本
        detector.stop();
        detector.stop(); // 幂等重复关闭
        assertThat(detector.isRunning()).isFalse();
        assertThat(detector.queueSize()).isZero();
        assertThat(detector.estimateCount("GracefulKey")).isEqualTo(40L);

        // 停机后再次 flushNow 不应阻塞或抛异常
        detector.flushNow();

        // 停机后写入样本必须计入 dropped_shutdown 且不再入队
        detector.recordAccess("AfterStop1");
        detector.recordAccess("AfterStop2");
        assertThat(detector.queueSize()).isZero();
        assertThat(sampleCounter(registry, "enqueued")).isEqualTo(40.0);
        assertThat(sampleCounter(registry, "dropped_shutdown")).isEqualTo(2.0);
    }

    private static double sampleCounter(SimpleMeterRegistry registry, String result) {
        return registry.get(HeavyKeeperHotkeyDetector.SAMPLES_METRIC)
                .tag(HeavyKeeperHotkeyDetector.RESULT_TAG, result)
                .counter()
                .count();
    }

    private static final class MutableClock extends Clock {

        private final AtomicLong epochMillis;
        private final ZoneId zone;

        private MutableClock(Instant initialInstant) {
            this(initialInstant, ZoneOffset.UTC);
        }

        private MutableClock(Instant initialInstant, ZoneId zone) {
            this.epochMillis = new AtomicLong(initialInstant.toEpochMilli());
            this.zone = zone;
        }

        void advance(Duration delta) {
            epochMillis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMillis.get());
        }
    }
}
