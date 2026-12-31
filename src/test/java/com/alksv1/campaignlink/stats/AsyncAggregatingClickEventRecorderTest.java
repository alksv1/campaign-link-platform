package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.DirectClickBatchDispatcher;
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

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, registry, FIXED_CLOCK
        )) {
            recorder.start();

            String iosWechatUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) Mobile/15E148 MicroMessenger/8.0.49";
            LocalDateTime second10 = LocalDateTime.of(2026, 6, 15, 4, 12, 10);
            LocalDateTime second55 = LocalDateTime.of(2026, 6, 15, 4, 12, 55);

            // 显式 clickedAt 同分钟两条 + clickedAt=null 命中 FIXED_CLOCK 同 UTC 分钟一条 -> 合并为 1 个桶 count=3
            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.1", second10));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.2", second55));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "AbCd1234", "wechat", null, iosWechatUa, "10.0.0.3", null));

            recorder.flushNow();

            // 再触发一次刷盘以验证不同批次 batchId 全局唯一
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

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, registry, FIXED_CLOCK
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
    void flushesImmediatelyWhenMaxBatchEventsThresholdIsReached() throws Exception {
        CountDownLatch batchFlushed = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(60), 5, 500, Duration.ofSeconds(2)
        );

        ClickBatchDispatcher dispatcher = batch -> {
            dispatched.add(batch);
            batchFlushed.countDown();
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatcher, registry, FIXED_CLOCK
        )) {
            recorder.start();

            for (int i = 0; i < 5; i++) {
                recorder.record(new ClickEventRecordCommand(1L, 10L, "EvtThr01", "wechat", null, "curl/8.7.1", null));
            }

            assertThat(batchFlushed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatched).hasSize(1);
            assertThat(dispatched.get(0).buckets()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "BOT", "CURL", 5L)
            );
        }
    }

    @Test
    void flushesImmediatelyWhenMaxBatchBucketsThresholdIsReached() throws Exception {
        CountDownLatch batchFlushed = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(60), 10000, 3, Duration.ofSeconds(2)
        );

        ClickBatchDispatcher dispatcher = batch -> {
            dispatched.add(batch);
            batchFlushed.countDown();
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatcher, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "BktThr01", "ch-1", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 11L, "BktThr02", "ch-2", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 12L, "BktThr03", "ch-3", null, null, null));

            assertThat(batchFlushed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatched).hasSize(1);
            assertThat(dispatched.get(0).buckets()).hasSize(3);
        }
    }

    @Test
    void flushesAutomaticallyWhenFlushIntervalElapses() throws Exception {
        CountDownLatch batchFlushed = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofMillis(80), 10000, 500, Duration.ofSeconds(2)
        );

        ClickBatchDispatcher dispatcher = batch -> {
            dispatched.add(batch);
            batchFlushed.countDown();
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatcher, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "TimFlsh1", "wechat", null, "wrk/4.2.0", null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "TimFlsh1", "wechat", null, "wrk/4.2.0", null));

            assertThat(batchFlushed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(dispatched).hasSize(1);
            assertThat(dispatched.get(0).buckets()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "wechat", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "BOT", "WRK", 2L)
            );
        }
    }

    @Test
    void dropsOverflowWithoutBlockingWhenQueueIsSaturated() throws Exception {
        CountDownLatch dispatcherEntered = new CountDownLatch(1);
        CountDownLatch releaseDispatcher = new CountDownLatch(1);
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 2, Duration.ofSeconds(60), 1, 500, Duration.ofSeconds(2)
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
                props, blockingDispatcher, registry, FIXED_CLOCK
        )) {
            recorder.start();

            // 第 1 条立即触发 maxBatchEvents=1 并在 dispatcher 中阻塞后台线程
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Sat00001", "wechat", null, null, null));
            assertThat(dispatcherEntered.await(2, TimeUnit.SECONDS)).isTrue();

            // 后台线程阻塞期间，队列容量=2，连续写入 5 条不得阻塞，2 条入队 + 3 条溢出丢弃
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
        }

        long totalDispatchedClicks = dispatched.stream()
                .flatMap(batch -> batch.buckets().stream())
                .mapToLong(ClickStatsBucket::clickCount)
                .sum();
        assertThat(totalDispatchedClicks).isEqualTo(3L);
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "success")).isEqualTo(3.0);
    }

    @Test
    void isolatesDispatcherFailureAndKeepsBackgroundThreadAliveForSubsequentBatches() {
        AtomicInteger callCount = new AtomicInteger(0);
        List<ClickStatsBatch> succeededBatches = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(30), 1000, 500, Duration.ofSeconds(2)
        );

        ClickBatchDispatcher flakyDispatcher = batch -> {
            if (callCount.incrementAndGet() == 1) {
                throw new RuntimeException("Simulated transient MySQL failure");
            }
            succeededBatches.add(batch);
        };

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, flakyDispatcher, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Fail0001", "wechat", null, null, null));
            recorder.flushNow();

            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "failed")).isEqualTo(1.0);
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "success")).isZero();
            assertThat(recorder.isRunning()).isTrue();

            recorder.record(new ClickEventRecordCommand(1L, 10L, "Ok000002", "douyin", null, null, null));
            recorder.flushNow();

            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "failed")).isEqualTo(1.0);
            assertThat(counter(registry, AsyncAggregatingClickEventRecorder.FLUSHES_METRIC, "success")).isEqualTo(1.0);
            assertThat(succeededBatches).hasSize(1);
            assertThat(succeededBatches.get(0).buckets()).containsExactly(
                    new ClickStatsBucket(1L, 10L, "douyin", LocalDateTime.of(2026, 6, 15, 4, 12, 0), "UNKNOWN", "UNKNOWN", 1L)
            );
        }
    }

    @Test
    void drainsAllQueuedEventsOnGracefulShutdownAndDropsPostShutdownEvents() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 1024, Duration.ofSeconds(60), 50, 500, Duration.ofSeconds(3)
        );

        AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, registry, FIXED_CLOCK
        );
        recorder.start();

        // 写入 125 条（跨越 50 + 50 + 25 三个批次），不调用 flushNow，直接关闭验证优雅排空
        for (int i = 0; i < 125; i++) {
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Shut0001", "wechat", null, "curl/8.7.1", null));
        }
        recorder.stop();
        // 幂等再次调用 stop() 不报错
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

        // 停机后再写入事件必须计入 dropped_shutdown 且不再入队
        recorder.record(new ClickEventRecordCommand(1L, 10L, "AfterSt1", "wechat", null, null, null));
        recorder.record(new ClickEventRecordCommand(1L, 10L, "AfterSt2", "wechat", null, null, null));

        assertThat(recorder.queueSize()).isZero();
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "enqueued")).isEqualTo(125.0);
        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "dropped_shutdown")).isEqualTo(2.0);
    }

    @Test
    void ignoresNullOrInvalidCommandsAndSafelyTruncatesOverlengthChannel() {
        List<ClickStatsBatch> dispatched = new CopyOnWriteArrayList<>();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AsyncStatsProperties props = new AsyncStatsProperties(
                true, 64, Duration.ofSeconds(30), 100, 100, Duration.ofSeconds(2)
        );

        try (AsyncAggregatingClickEventRecorder recorder = new AsyncAggregatingClickEventRecorder(
                props, dispatched::add, registry, FIXED_CLOCK
        )) {
            recorder.start();

            recorder.record(null);
            recorder.record(new ClickEventRecordCommand(null, 10L, "Bad00001", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(0L, 10L, "Bad00002", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, null, "Bad00003", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 0L, "Bad00004", "wechat", null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00005", null, null, null, null));
            recorder.record(new ClickEventRecordCommand(1L, 10L, "Bad00006", "   ", null, null, null));

            String longChannel = "c".repeat(ClickStatsBucket.MAX_CHANNEL_LENGTH - 1) + "\uD83D\uDE00tail";
            recorder.record(new ClickEventRecordCommand(1L, 10L, "OkLong01", longChannel, null, null, null));
            recorder.flushNow();
        }

        assertThat(counter(registry, AsyncAggregatingClickEventRecorder.EVENTS_METRIC, "enqueued")).isEqualTo(1.0);
        assertThat(dispatched).hasSize(1);
        assertThat(dispatched.get(0).buckets().get(0).channel())
                .isEqualTo("c".repeat(ClickStatsBucket.MAX_CHANNEL_LENGTH - 1));
    }

    private static double counter(SimpleMeterRegistry registry, String name, String result) {
        return registry.get(name)
                .tag(AsyncAggregatingClickEventRecorder.RESULT_TAG, result)
                .counter()
                .count();
    }
}
