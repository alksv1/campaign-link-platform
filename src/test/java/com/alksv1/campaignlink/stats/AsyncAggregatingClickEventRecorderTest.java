package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.DirectClickBatchDispatcher;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AsyncAggregatingClickEventRecorderTest {

    private static final Instant FIXED_INSTANT = Instant.parse("2026-06-15T04:12:47Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

    @Test
    void directClickBatchDispatcherDelegatesToBatchService() {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        ClickStatsBatch batch = new ClickStatsBatch("direct-001", List.of(
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "MOBILE", "WECHAT", 2L)
        ));
        when(batchService.persistBatch(batch)).thenReturn(BatchPersistResult.APPLIED);

        DirectClickBatchDispatcher dispatcher = new DirectClickBatchDispatcher(batchService);
        dispatcher.dispatch(batch);

        verify(batchService).persistBatch(batch);
    }

    @Test
    void aggregatesSameMinuteAndDimensionsIntoSingleBucketWithUniqueBatchIds() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        )) {
            recorder.start();

            String iosWechatUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0.49";
            LocalDateTime second10 = LocalDateTime.of(2026, 6, 15, 4, 12, 10);
            LocalDateTime second55 = LocalDateTime.of(2026, 6, 15, 4, 12, 55);

            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.1", second10));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.2", second55));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.3", null));

            recorder.flushNow();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.4", null));
            recorder.flushNow();
        }

        assertThat(dispatched).hasSize(2);
        assertThat(dispatched.get(0).batchId()).isNotEqualTo(dispatched.get(1).batchId());
        assertThat(dispatched.get(0).buckets()).containsExactly(
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "MOBILE", "WECHAT", 3L)
        );
        assertThat(dispatched.get(1).buckets()).containsExactly(
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "MOBILE", "WECHAT", 1L)
        );
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "enqueued")).isEqualTo(4.0);
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "success")).isEqualTo(2.0);
    }

    @Test
    void separatesDistinctMinutesChannelsAndUserAgentDimensionsIntoDistinctBuckets() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        )) {
            recorder.start();

            LocalDateTime min1 = LocalDateTime.of(2026, 6, 15, 4, 12, 5);
            LocalDateTime min2 = LocalDateTime.of(2026, 6, 15, 4, 13, 5);
            String desktopChrome = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/126.0.0.0 Safari/537.36";

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Code0001", "wechat", null, desktopChrome, null, min1));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Code0001", "wechat", null, desktopChrome, null, min2));
            recorder.record(new ClickEventRecordCommand(1L, 11L, "Code0002", "douyin", null, desktopChrome, null, min1));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Code0001", "wechat", null, "curl/8.7.1", null, min1));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Code0001", "wechat", null, null, null, min1));

            recorder.flushNow();
        }

        assertThat(dispatched).hasSize(1);
        assertThat(dispatched.get(0).buckets()).containsExactlyInAnyOrder(
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "DESKTOP", "CHROME", 1L),
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 13, 0), "DESKTOP", "CHROME", 1L),
                new ClickStatsBucket(1L, 11L, "douyin", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "DESKTOP", "CHROME", 1L),
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "BOT", "CURL", 1L),
                new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "UNKNOWN", "UNKNOWN", 1L)
        );
    }

    @Test
    void flushesImmediatelyWhenMaxBatchEventsMaxBucketsOrFlushIntervalReached() throws Exception {
        CountDownLatch batchFlushed = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofMillis(80), 5, 3, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        ClickBatchDispatcher dispatcher = batch -> {
            dispatched.add(batch);
            batchFlushed.countDown();
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatcher, controller, registry, FIXED_CLOCK
        )) {
            recorder.start();
            for (int i = 0; i < 5; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "EvtThr01", "wechat", null, "curl/8.7.1", null));
            }
            assertThat(batchFlushed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatched.get(0).buckets()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "BOT", "CURL", 5L)
            );
        }
    }

    @Test
    void dropsOverflowWithoutBlockingWhenQueueIsSaturatedAndTracksApproximateQueueSize() throws Exception {
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 2, Duration.ofSeconds(60), 1, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController disabledController = new StatsDegradationController(
                new StatsDegradationProperties(false, null, 0.85, 0.50, 3,
                        Duration.ofSeconds(15), Duration.ofSeconds(5)),
                registry,
                FIXED_CLOCK
        );

        ClickBatchDispatcher blockingDispatcher = batch -> {
            dispatched.add(batch);
            if (dispatched.size() == 1) {
                dispatcherEntered.countDown();
                try {
                    releaseDispatcher.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, blockingDispatcher, disabledController, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Sat00001", "wechat", null, null, null));
            assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            for (int i = 0; i < 5; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "Sat00001", "wechat", null, null, null));
            }
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(elapsedMillis).isLessThan(200L);
            assertThat(recorder.queueSize()).isEqualTo(2);
            assertThat(registry.get(AsyncAggregatingClickEventRecorder.QUEUE_SIZE_METRIC).gauge().value()).isEqualTo(2.0);
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "enqueued")).isEqualTo(3.0);
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_queue_full")).isEqualTo(3.0);

            releaseDispatcher.countDown();
            recorder.flushNow();
            assertThat(recorder.queueSize()).isZero();
        }
    }

    @Test
    void isolatesDispatcherFailureAndKeepsBackgroundThreadAliveForSubsequentBatches() {
        AtomicInteger callCount = new AtomicInteger(0);
        List<ClickStatsBatch> succeededBatches = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        ClickBatchDispatcher flakyDispatcher = batch -> {
            if (callCount.incrementAndGet() == 1) {
                throw new RuntimeException("Simulated transient MySQL failure");
            }
            succeededBatches.add(batch);
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, flakyDispatcher, controller, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Fail0001", "wechat", null, null, null));
            recorder.flushNow();

            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "failed")).isEqualTo(1.0);
            assertThat(recorder.isRunning()).isTrue();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Ok000002", "douyin", null, null, null));
            recorder.flushNow();

            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "success")).isEqualTo(1.0);
            assertThat(succeededBatches).hasSize(1);
        }
    }

    @Test
    void drainsAllQueuedEventsOnGracefulShutdownAndDropsPostShutdownEvents() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(60), 50, 500, Duration.ofSeconds(3)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        );
        recorder.start();

        for (int i = 0; i < 125; i++) {
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Shut0001", "wechat", null, "curl/8.7.1", null));
        }
        recorder.stop();
        recorder.stop();

        assertThat(recorder.isRunning()).isFalse();
        assertThat(recorder.queueSize()).isZero();

        long totalClicks = dispatched.stream()
                .flatMap(batch -> batch.buckets().stream())
                .mapToLong(ClickStatsBucket::clickCount)
                .sum();
        assertThat(totalClicks).isEqualTo(125L);
        Set<String> uniqueBatchIds = dispatched.stream().map(ClickStatsBatch::batchId).collect(Collectors.toSet());
        assertThat(uniqueBatchIds).hasSize(dispatched.size());

        recorder.record(new ClickEventRecordCommand(1L, 10L, "AfterSt1", "wechat", null, null, null));
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_shutdown")).isEqualTo(1.0);
    }

    @Test
    void ignoresNullOrInvalidCommandsAndSafelyTruncatesOverlengthChannel() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 64, Duration.ofSeconds(30), 100, 100, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, controller, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(null);
            recorder.record(new ClickEventRecordCommand(null, 10L, "Bad00001", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(0L, 10L, "Bad00002", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, null, "Bad00003", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 0L, "Bad00004", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00005", null, null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00006", "   ", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00007", "\u0001", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00008", " \u0007 \u3000 ", null, null, null));

            String longChannel = "c".repeat(ClickStatsBucket.MAX_CHANNEL_LENGTH - 1) + "\uD83D\uDE00tail";
            recorder.record(new ClickEventRecordCommand(1L, 10L, "OkLong01", longChannel, null, null, null));
            recorder.flushNow();

            assertThat(recorder.isRunning()).isTrue();
            recorder.record(new ClickEventRecordCommand(1L, 10L, "OkNext02", "  wechat  ", null, null, null));
            recorder.flushNow();
        }

        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "enqueued")).isEqualTo(2.0);
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_malformed")).isEqualTo(9.0);
        assertThat(dispatched).hasSize(2);
        assertThat(dispatched.get(0).buckets().get(0).channel())
                .isEqualTo("c".repeat(ClickStatsBucket.MAX_CHANNEL_LENGTH - 1));
        assertThat(dispatched.get(1).buckets().get(0).channel()).isEqualTo("wechat");
    }

    @Test
    void shedsEventsOnRepeatedDispatchFailuresAndAutomaticallyResumesAfterCooldown() {
        StatsDegradationControllerTest.MutableClock clock = new StatsDegradationControllerTest.MutableClock(FIXED_INSTANT);
        List<ClickStatsBatch> succeededBatches = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 64, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        AtomicBoolean shouldFail = new AtomicBoolean(true);
        ClickBatchDispatcher dispatcher = batch -> {
            if (shouldFail.get()) {
                throw new RuntimeException("Simulated downstream outage");
            }
            succeededBatches.add(batch);
        };

        String chromeUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/126.0.0.0 Safari/537.36";

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatcher, controller, registry, clock
        )) {
            recorder.start();

            for (int i = 0; i < 3; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "Outage01", "wechat", null, chromeUa, null));
                recorder.flushNow();
            }
            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);

            for (int i = 0; i < 5; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "Shed0001", "wechat", null, chromeUa, null));
            }
            assertThat(recorder.queueSize()).isZero();
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_degraded")).isEqualTo(5.0);

            shouldFail.set(false);
            clock.advance(Duration.ofSeconds(15));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Probe001", "wechat", null, chromeUa, null));
            recorder.flushNow();

            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.NORMAL);
            assertThat(controller.consecutiveFailures()).isZero();
            assertThat(succeededBatches).hasSize(1);
            assertThat(succeededBatches.get(0).buckets()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 13, 0), "DESKTOP", "CHROME", 1L)
            );
        }
    }

    @Test
    void entersSheddingOnQueueSaturationAndRecoversOnIdleWorkerTicks() throws Exception {
        StatsDegradationControllerTest.MutableClock clock = new StatsDegradationControllerTest.MutableClock(FIXED_INSTANT);
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();

        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 10, Duration.ofMillis(50), 1, 500, Duration.ofSeconds(2)
        );
        StatsDegradationController controller = new StatsDegradationController(
                StatsDegradationProperties.defaults(), registry, clock
        );

        ClickBatchDispatcher blockingDispatcher = batch -> {
            dispatched.add(batch);
            if (dispatched.size() == 1) {
                dispatcherEntered.countDown();
                try {
                    releaseDispatcher.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, blockingDispatcher, controller, registry, clock
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Block001", "wechat", null, "curl/8.7.1", null));
            assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // Fill 9/10 slots -> next record sees 0.90 >= 0.85 -> enters SHEDDING
            for (int i = 0; i < 9; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "Fill0001", "wechat", null, "curl/8.7.1", null));
            }
            assertThat(recorder.queueSize()).isEqualTo(9);

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Shed0001", "wechat", null, "curl/8.7.1", null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Shed0002", "wechat", null, "curl/8.7.1", null));
            assertThat(controller.currentLevel()).isEqualTo(StatsDegradationLevel.SHEDDING);
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_degraded")).isEqualTo(2.0);

            releaseDispatcher.countDown();
            recorder.flushNow();
            assertThat(recorder.queueSize()).isZero();

            clock.advance(Duration.ofSeconds(5));
            awaitLevel(controller, StatsDegradationLevel.NORMAL);
            assertThat(registry.get(StatsDegradationController.LEVEL_METRIC).gauge().value()).isZero();
        }
    }

    @Test
    void drainsAlreadyQueuedEventsOnGracefulShutdownEvenWhenSheddingForced() throws Exception {
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 10, Duration.ofSeconds(60), 1, 500, Duration.ofSeconds(3)
        );
        StatsDegradationController controller = defaultController(registry, FIXED_CLOCK);

        ClickBatchDispatcher blockingDispatcher = batch -> {
            dispatched.add(batch);
            if (dispatched.size() == 1) {
                dispatcherEntered.countDown();
                try {
                    releaseDispatcher.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, blockingDispatcher, controller, registry, FIXED_CLOCK
        );
        recorder.start();

        recorder.record(new ClickEventRecordCommand(1L, 10L, "Drain001", "wechat", null, null, null));
        assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 3; i++) {
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Drain001", "wechat", null, null, null));
        }

        controller.setManualOverride(StatsDegradationLevel.SHEDDING);
        recorder.record(new ClickEventRecordCommand(1L, 10L, "Shed0001", "wechat", null, null, null));
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_degraded")).isEqualTo(1.0);

        releaseDispatcher.countDown();
        recorder.stop();

        long totalClicks = dispatched.stream()
                .flatMap(batch -> batch.buckets().stream())
                .mapToLong(ClickStatsBucket::clickCount)
                .sum();
        assertThat(totalClicks).isEqualTo(4L);
    }

    private static StatsDegradationController defaultController(SimpleMeterRegistry registry, Clock clock) {
        return new StatsDegradationController(StatsDegradationProperties.defaults(), registry, clock);
    }

    private static void awaitLevel(StatsDegradationController controller, StatsDegradationLevel expected) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (controller.currentLevel() != expected && System.nanoTime() < deadlineNanos) {
            Thread.sleep(15);
        }
        assertThat(controller.currentLevel()).isEqualTo(expected);
    }

    private static double counter(SimpleMeterRegistry registry, String name, String result) {
        return registry.get(name)
                .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, result)
                .counter()
                .count();
    }
}
