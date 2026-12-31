package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import com.alksv1.campaignlink.stats.support.UserAgentParser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于有界队列与单后台聚合线程的异步点击事件记录器（解耦 302 跳转与同步 MySQL 写入）。
 *
 * <p>核心设计：
 * <ol>
 *   <li>HTTP 302 热路径无锁读取近似队列深度，交由 {@link StatsDegradationController} 评估三级降级水位：
 *       {@link StatsDegradationLevel#LEVEL_2} 下直接短路丢弃不分配事件对象；
 *       {@link StatsDegradationLevel#LEVEL_1} 下不保留原始 {@code User-Agent} 字符串；
 *       正常态执行一次 {@link ArrayBlockingQueue#offer(Object)}，获取一次队列锁，不等待空位，队列满时限频告警并丢弃；</li>
 *   <li>单一后台守护线程 {@value #WORKER_THREAD_NAME} 独占普通 {@link HashMap} 完成分钟截断与点击累加，
 *       零并发 Map 竞争；在 {@link StatsDegradationLevel#LEVEL_1} 轻量化模式下跳过 UA 解析，保留 100% 精确 PV
 *       并按确定性步长对渠道归因采样（未采样部分归入 {@value StatsDegradationLevel#LEVEL_1_UNSAMPLED_CHANNEL}）；</li>
 *   <li>实现 {@link SmartLifecycle}（phase {@code 0}），在 Spring 关闭 Web 容器之后、关闭 HikariCP 数据源之前
 *       自动排空队列并将尾批落库，单次分发异常被隔离而不终止后台线程，并向降级控制器上报分发成功/失败以驱动自保护与恢复。</li>
 * </ol></p>
 */
@Service
@ConditionalOnProperty(
        prefix = "campaign-link.stats.async",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
public class AsyncAggregatingClickEventRecorder implements ClickEventRecorder, SmartLifecycle, AutoCloseable {

    public static final String EVENTS_METRIC = "campaignlink.stats.async.events";
    public static final String FLUSHES_METRIC = "campaignlink.stats.async.flushes";
    public static final String QUEUE_SIZE_METRIC = "campaignlink.stats.async.queue.size";
    public static final String RESULT_TAG = "result";
    public static final String WORKER_THREAD_NAME = "click-stats-aggregator";

    private static final Logger log = LoggerFactory.getLogger(AsyncAggregatingClickEventRecorder.class);
    private static final long LOG_THROTTLE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_DRAIN_CHUNK_SIZE = 1024;

    private final AsyncStatsProperties properties;
    private final ClickBatchDispatcher clickBatchDispatcher;
    private final StatsDegradationController degradationController;
    private final Clock clock;
    private final ArrayBlockingQueue<QueuedClickEvent> queue;
    private final AtomicInteger approximateQueueSize = new AtomicInteger();

    private final Counter enqueuedCounter;
    private final Counter droppedQueueFullCounter;
    private final Counter droppedShutdownCounter;
    private final Counter droppedDegradedCounter;
    private final Counter flushSuccessCounter;
    private final Counter flushFailedCounter;

    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong lastQueueFullLogNanos = new AtomicLong(System.nanoTime() - LOG_THROTTLE_INTERVAL_NANOS);
    private final AtomicLong suppressedQueueFullLogs = new AtomicLong(0L);
    private final AtomicLong lastDegradedLogNanos = new AtomicLong(System.nanoTime() - LOG_THROTTLE_INTERVAL_NANOS);
    private final AtomicLong suppressedDegradedLogs = new AtomicLong(0L);

    private final Object lifecycleLock = new Object();
    private final ReentrantLock interruptLock = new ReentrantLock();
    private final ConcurrentLinkedQueue<CompletableFuture<Void>> pendingFlushWaiters = new ConcurrentLinkedQueue<>();

    private volatile boolean polling;
    private volatile boolean workerExited;
    private volatile Thread workerThread;

    public AsyncAggregatingClickEventRecorder(
            AsyncStatsProperties properties,
            ClickBatchDispatcher clickBatchDispatcher,
            StatsDegradationController degradationController,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clickBatchDispatcher = Objects.requireNonNull(clickBatchDispatcher, "clickBatchDispatcher must not be null");
        this.degradationController = Objects.requireNonNull(degradationController, "degradationController must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.queue = new ArrayBlockingQueue<>(properties.queueCapacity());

        // 构造期预注册全部指标与标签组合，确保 /actuator/metrics 立即可见
        this.enqueuedCounter = registerEventsCounter(meterRegistry, "enqueued");
        this.droppedQueueFullCounter = registerEventsCounter(meterRegistry, "dropped_queue_full");
        this.droppedShutdownCounter = registerEventsCounter(meterRegistry, "dropped_shutdown");
        this.droppedDegradedCounter = registerEventsCounter(meterRegistry, "dropped_degraded");
        this.flushSuccessCounter = registerFlushesCounter(meterRegistry, "success");
        this.flushFailedCounter = registerFlushesCounter(meterRegistry, "failed");
        Gauge.builder(QUEUE_SIZE_METRIC, this, AsyncAggregatingClickEventRecorder::queueSize)
                .description("Approximate number of click events queued in the async aggregator")
                .register(meterRegistry);
    }

    @Override
    public void record(ClickEventRecordCommand command) {
        if (command == null) {
            log.warn("忽略空的点击事件记录命令");
            return;
        }
        if (command.campaignId() == null || command.campaignId() <= 0
                || command.trackingLinkId() == null || command.trackingLinkId() <= 0
                || command.channel() == null || command.channel().isBlank()) {
            log.warn(
                    "忽略字段不完整的点击事件记录命令: campaignId={}, trackingLinkId={}, channel={}",
                    command.campaignId(),
                    command.trackingLinkId(),
                    command.channel()
            );
            return;
        }
        if (!accepting.get()) {
            droppedShutdownCounter.increment();
            return;
        }

        StatsDegradationLevel level = degradationController.evaluate(queueSize(), properties.queueCapacity());
        if (level == StatsDegradationLevel.LEVEL_2) {
            droppedDegradedCounter.increment();
            logDegradedShedThrottled(command);
            return;
        }

        LocalDateTime explicitClickedAt = command.clickedAt();
        Instant fallbackClickedInstant = explicitClickedAt == null ? clock.instant() : null;
        boolean degradedLevel1 = (level == StatsDegradationLevel.LEVEL_1);
        QueuedClickEvent event = new QueuedClickEvent(
                command.campaignId(),
                command.trackingLinkId(),
                command.channel(),
                degradedLevel1 ? null : command.userAgent(),
                explicitClickedAt,
                fallbackClickedInstant,
                degradedLevel1
        );

        if (!queue.offer(event)) {
            droppedQueueFullCounter.increment();
            logQueueFullThrottled(command);
            return;
        }
        approximateQueueSize.incrementAndGet();

        // 并发停机保护：若停机线程在 offer 完成前已结束排空并退出，移除遗留事件并归类为 dropped_shutdown
        if (!accepting.get() && workerExited && queue.remove(event)) {
            approximateQueueSize.decrementAndGet();
            droppedShutdownCounter.increment();
            return;
        }
        enqueuedCounter.increment();
    }

    /**
     * 显式触发一次同步刷盘，阻塞至当前已在队列与内存聚合表中的事件全部派发完毕（供确定性测试与排障使用）。
     */
    public void flushNow() {
        flushNow(properties.shutdownTimeout());
    }

    /**
     * 带超时上限的显式刷盘。
     */
    public void flushNow(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        long timeoutMillis = Math.max(1L, timeout.toMillis());
        if (!running.get()) {
            Thread activeWorker = this.workerThread;
            if (activeWorker != null && activeWorker.isAlive()) {
                try {
                    activeWorker.join(timeoutMillis);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for aggregator shutdown drain", interruptedException);
                }
            }
            return;
        }

        CompletableFuture<Void> waiter = new CompletableFuture<>();
        pendingFlushWaiters.add(waiter);
        if (workerExited) {
            waiter.complete(null);
            return;
        }
        wakeWorker();

        try {
            waiter.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for async click aggregator flush", interruptedException);
        } catch (TimeoutException timeoutException) {
            throw new IllegalStateException(
                    "Timed out after " + timeoutMillis + "ms waiting for async click aggregator flush",
                    timeoutException
            );
        } catch (ExecutionException executionException) {
            throw new IllegalStateException("Unexpected error waiting for async click aggregator flush", executionException.getCause());
        }
    }

    public int queueSize() {
        // 消费可能先于 offer 后的递增。仅在读取时限幅，保留增减差值，排空时自然归零。
        return Math.clamp(approximateQueueSize.get(), 0, properties.queueCapacity());
    }

    public int queueCapacity() {
        return properties.queueCapacity();
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            accepting.set(true);
            workerExited = false;
            running.set(true);
            Thread thread = new Thread(this::runAggregatorLoop, WORKER_THREAD_NAME);
            thread.setDaemon(true);
            this.workerThread = thread;
            thread.start();
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            accepting.set(false);
            boolean wasRunning = running.getAndSet(false);
            Thread activeWorker = this.workerThread;
            if (!wasRunning && (activeWorker == null || !activeWorker.isAlive())) {
                return;
            }
            wakeWorker();
            if (activeWorker != null && activeWorker.isAlive()) {
                long timeoutMillis = Math.max(1L, properties.shutdownTimeout().toMillis());
                try {
                    activeWorker.join(timeoutMillis);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    log.warn(
                            "异步点击聚合器关闭等待被中断: remainingQueueSize={}",
                            queueSize(),
                            interruptedException
                    );
                    return;
                }
                if (activeWorker.isAlive()) {
                    log.warn(
                            "异步点击聚合器关闭等待超时，仍有未排空事件: shutdownTimeout={}, remainingQueueSize={}",
                            properties.shutdownTimeout(),
                            queueSize()
                    );
                }
            }
        }
    }

    @Override
    public void close() {
        stop();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // 低于 WebServerStartStopLifecycle（Integer.MAX_VALUE - 1），确保先停流量再排空队列，
        // 且整体早于 DisposableBean（HikariCP DataSource.close）执行，保障尾批落库连接可用
        return 0;
    }

    private void runAggregatorLoop() {
        final long flushIntervalNanos = properties.flushInterval().toNanos();
        final int maxBatchEvents = properties.maxBatchEvents();
        final int maxBatchBuckets = properties.maxBatchBuckets();
        final int drainChunkSize = Math.min(maxBatchEvents, MAX_DRAIN_CHUNK_SIZE);

        Map<BucketKey, Long> pendingMap = new HashMap<>();
        List<QueuedClickEvent> drainBuffer = new ArrayList<>(drainChunkSize);
        Level1ChannelSampler channelSampler = new Level1ChannelSampler(degradationController.level1ChannelSampleRate());
        int bufferedEvents = 0;
        long windowStartNanos = 0L;

        try {
            while (running.get() || !queue.isEmpty() || !pendingMap.isEmpty() || !pendingFlushWaiters.isEmpty()) {
                List<CompletableFuture<Void>> flushWaiters = pollAllFlushWaiters();
                if (!flushWaiters.isEmpty()) {
                    // 显式刷盘需按真实队列快照排空，不能依赖可能滞后的近似值。
                    int targetDrain = queue.size();
                    int drainedTotal = 0;
                    while (drainedTotal < targetDrain) {
                        int limit = Math.min(drainChunkSize, targetDrain - drainedTotal);
                        int drained = drainEvents(drainBuffer, limit);
                        if (drained == 0) {
                            break;
                        }
                        drainedTotal += drained;
                        for (int i = 0; i < drained; i++) {
                            if (pendingMap.isEmpty()) {
                                windowStartNanos = System.nanoTime();
                            }
                            aggregateEvent(drainBuffer.get(i), pendingMap, channelSampler);
                            bufferedEvents++;
                            if (bufferedEvents >= maxBatchEvents || pendingMap.size() >= maxBatchBuckets) {
                                flushPending(pendingMap);
                                bufferedEvents = 0;
                            }
                        }
                    }
                    if (!pendingMap.isEmpty()) {
                        flushPending(pendingMap);
                        bufferedEvents = 0;
                    }
                    degradationController.evaluate(queueSize(), properties.queueCapacity());
                    completeWaiters(flushWaiters);
                    continue;
                }

                if (!running.get()) {
                    int drained = drainEvents(drainBuffer, drainChunkSize);
                    if (drained > 0) {
                        for (int i = 0; i < drained; i++) {
                            if (pendingMap.isEmpty()) {
                                windowStartNanos = System.nanoTime();
                            }
                            aggregateEvent(drainBuffer.get(i), pendingMap, channelSampler);
                            bufferedEvents++;
                            if (bufferedEvents >= maxBatchEvents || pendingMap.size() >= maxBatchBuckets) {
                                flushPending(pendingMap);
                                bufferedEvents = 0;
                            }
                        }
                        continue;
                    }
                    if (!pendingMap.isEmpty()) {
                        flushPending(pendingMap);
                        bufferedEvents = 0;
                    }
                    continue;
                }

                long waitNanos;
                if (pendingMap.isEmpty()) {
                    waitNanos = flushIntervalNanos;
                } else {
                    long elapsedNanos = System.nanoTime() - windowStartNanos;
                    if (elapsedNanos >= flushIntervalNanos) {
                        flushPending(pendingMap);
                        bufferedEvents = 0;
                        continue;
                    }
                    waitNanos = flushIntervalNanos - elapsedNanos;
                }

                QueuedClickEvent first = pollNextEvent(waitNanos);
                if (first != null) {
                    approximateQueueSize.decrementAndGet();
                    if (pendingMap.isEmpty()) {
                        windowStartNanos = System.nanoTime();
                    }
                    aggregateEvent(first, pendingMap, channelSampler);
                    bufferedEvents++;
                    if (bufferedEvents >= maxBatchEvents || pendingMap.size() >= maxBatchBuckets) {
                        flushPending(pendingMap);
                        bufferedEvents = 0;
                    }

                    int drained = drainEvents(drainBuffer, drainChunkSize);
                    for (int i = 0; i < drained; i++) {
                        if (pendingMap.isEmpty()) {
                            windowStartNanos = System.nanoTime();
                        }
                        aggregateEvent(drainBuffer.get(i), pendingMap, channelSampler);
                        bufferedEvents++;
                        if (bufferedEvents >= maxBatchEvents || pendingMap.size() >= maxBatchBuckets) {
                            flushPending(pendingMap);
                            bufferedEvents = 0;
                        }
                    }
                }

                if (!pendingMap.isEmpty() && (System.nanoTime() - windowStartNanos) >= flushIntervalNanos) {
                    flushPending(pendingMap);
                    bufferedEvents = 0;
                }

                degradationController.evaluate(queueSize(), properties.queueCapacity());
            }
        } finally {
            workerExited = true;
            // 最后一次判空与发布 workerExited 之间仍可能有在途 offer，后续入队由 record 自行移除。
            while (!running.get() && queue.poll() != null) {
                approximateQueueSize.decrementAndGet();
                droppedShutdownCounter.increment();
            }
            completeWaiters(pollAllFlushWaiters());
        }
    }

    private int drainEvents(List<QueuedClickEvent> buffer, int limit) {
        buffer.clear();
        int drained = queue.drainTo(buffer, limit);
        if (drained > 0) {
            approximateQueueSize.addAndGet(-drained);
        }
        return drained;
    }

    private QueuedClickEvent pollNextEvent(long waitNanos) {
        interruptLock.lock();
        try {
            if (!running.get() || !pendingFlushWaiters.isEmpty()) {
                return queue.poll();
            }
            polling = true;
        } finally {
            interruptLock.unlock();
        }
        try {
            return queue.poll(waitNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException ignored) {
            return null;
        } finally {
            interruptLock.lock();
            try {
                polling = false;
                Thread.interrupted();
            } finally {
                interruptLock.unlock();
            }
        }
    }

    private void wakeWorker() {
        interruptLock.lock();
        try {
            Thread activeWorker = this.workerThread;
            if (polling && activeWorker != null) {
                activeWorker.interrupt();
            }
        } finally {
            interruptLock.unlock();
        }
    }

    private List<CompletableFuture<Void>> pollAllFlushWaiters() {
        CompletableFuture<Void> first = pendingFlushWaiters.poll();
        if (first == null) {
            return List.of();
        }
        List<CompletableFuture<Void>> waiters = new ArrayList<>();
        waiters.add(first);
        CompletableFuture<Void> next;
        while ((next = pendingFlushWaiters.poll()) != null) {
            waiters.add(next);
        }
        return waiters;
    }

    private static void completeWaiters(List<CompletableFuture<Void>> waiters) {
        for (CompletableFuture<Void> waiter : waiters) {
            waiter.complete(null);
        }
    }

    private void aggregateEvent(
            QueuedClickEvent event,
            Map<BucketKey, Long> pendingMap,
            Level1ChannelSampler channelSampler
    ) {
        LocalDateTime statMinute = event.explicitClickedAt() != null
                ? event.explicitClickedAt().truncatedTo(ChronoUnit.MINUTES)
                : LocalDateTime.ofInstant(event.fallbackClickedInstant(), ZoneOffset.UTC)
                        .truncatedTo(ChronoUnit.MINUTES);
        boolean lightweight = event.degradedLevel1()
                || degradationController.currentLevel() != StatsDegradationLevel.LEVEL_0;

        UserAgentParser.ParsedUserAgent parsedUa;
        String channel;
        if (lightweight) {
            parsedUa = UserAgentParser.UNKNOWN;
            boolean sampled = channelSampler.nextSampled();
            degradationController.recordLevel1Event(sampled);
            channel = sampled
                    ? normalizeChannel(event.channel())
                    : StatsDegradationLevel.LEVEL_1_UNSAMPLED_CHANNEL;
        } else {
            parsedUa = UserAgentParser.parse(event.userAgent());
            channel = normalizeChannel(event.channel());
        }

        BucketKey key = new BucketKey(
                event.campaignId(),
                event.trackingLinkId(),
                channel,
                statMinute,
                parsedUa.deviceType(),
                parsedUa.browserType()
        );
        pendingMap.merge(key, 1L, Long::sum);
    }

    private void flushPending(Map<BucketKey, Long> pendingMap) {
        if (pendingMap.isEmpty()) {
            return;
        }
        List<ClickStatsBucket> buckets = new ArrayList<>(pendingMap.size());
        long totalClicks = 0L;
        for (Map.Entry<BucketKey, Long> entry : pendingMap.entrySet()) {
            long clickCount = entry.getValue();
            buckets.add(entry.getKey().toBucket(clickCount));
            totalClicks += clickCount;
        }
        pendingMap.clear();

        String batchId = UUID.randomUUID().toString();
        ClickStatsBatch batch = new ClickStatsBatch(batchId, buckets);
        try {
            clickBatchDispatcher.dispatch(batch);
            flushSuccessCounter.increment();
            degradationController.recordDispatchSuccess(queueSize(), properties.queueCapacity());
        } catch (RuntimeException exception) {
            flushFailedCounter.increment();
            degradationController.recordDispatchFailure(queueSize(), properties.queueCapacity());
            log.warn(
                    "异步点击聚合批次落库失败，已隔离异常以维持后台线程运行: batchId={}, bucketCount={}, totalClicks={}",
                    batchId,
                    buckets.size(),
                    totalClicks,
                    exception
            );
        }
    }

    private void logQueueFullThrottled(ClickEventRecordCommand command) {
        long now = System.nanoTime();
        long previous = lastQueueFullLogNanos.get();
        if (now - previous >= LOG_THROTTLE_INTERVAL_NANOS
                && lastQueueFullLogNanos.compareAndSet(previous, now)) {
            long suppressed = suppressedQueueFullLogs.getAndSet(0L);
            log.warn(
                    "异步点击聚合队列已满，已丢弃当前点击事件以保护 302 跳转延迟: queueCapacity={}, suppressedSinceLastLog={}, campaignId={}, trackingLinkId={}",
                    properties.queueCapacity(),
                    suppressed,
                    command.campaignId(),
                    command.trackingLinkId()
            );
        } else {
            suppressedQueueFullLogs.incrementAndGet();
        }
    }

    private void logDegradedShedThrottled(ClickEventRecordCommand command) {
        long now = System.nanoTime();
        long previous = lastDegradedLogNanos.get();
        if (now - previous >= LOG_THROTTLE_INTERVAL_NANOS
                && lastDegradedLogNanos.compareAndSet(previous, now)) {
            long suppressed = suppressedDegradedLogs.getAndSet(0L);
            log.warn(
                    "统计链路处于 Level 2 降级熔断态，已丢弃当前点击事件以保护 302 跳转延迟: queueSize={}, queueCapacity={}, suppressedSinceLastLog={}, campaignId={}, trackingLinkId={}",
                    queueSize(),
                    properties.queueCapacity(),
                    suppressed,
                    command.campaignId(),
                    command.trackingLinkId()
            );
        } else {
            suppressedDegradedLogs.incrementAndGet();
        }
    }

    private static String normalizeChannel(String rawChannel) {
        String trimmed = rawChannel.trim();
        if (trimmed.length() <= ClickStatsBucket.MAX_CHANNEL_LENGTH) {
            return trimmed;
        }
        int endIndex = ClickStatsBucket.MAX_CHANNEL_LENGTH;
        if (Character.isHighSurrogate(trimmed.charAt(endIndex - 1))) {
            endIndex--;
        }
        return trimmed.substring(0, endIndex);
    }

    private static Counter registerEventsCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(EVENTS_METRIC)
                .description("Number of click events processed by the async aggregator grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerFlushesCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(FLUSHES_METRIC)
                .description("Number of async click stats batch flushes grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    /**
     * 后台聚合线程独占的定点步长采样器（零锁、无溢出、跨任意批次规模严格满足采样率）。
     */
    private static final class Level1ChannelSampler {

        private static final int SCALE_BPS = 10_000;

        private final int thresholdBps;
        private int accumulator;

        private Level1ChannelSampler(double sampleRate) {
            this.thresholdBps = Math.min(SCALE_BPS, Math.max(1, (int) Math.round(sampleRate * SCALE_BPS)));
            this.accumulator = SCALE_BPS - this.thresholdBps;
        }

        private boolean nextSampled() {
            accumulator += thresholdBps;
            if (accumulator >= SCALE_BPS) {
                accumulator -= SCALE_BPS;
                return true;
            }
            return false;
        }
    }

    private record QueuedClickEvent(
            Long campaignId,
            Long trackingLinkId,
            String channel,
            String userAgent,
            LocalDateTime explicitClickedAt,
            Instant fallbackClickedInstant,
            boolean degradedLevel1
    ) {
    }

    private record BucketKey(
            Long campaignId,
            Long trackingLinkId,
            String channel,
            LocalDateTime statMinute,
            String deviceType,
            String browserType
    ) {
        ClickStatsBucket toBucket(long clickCount) {
            return new ClickStatsBucket(
                    campaignId,
                    trackingLinkId,
                    channel,
                    statMinute,
                    deviceType,
                    browserType,
                    clickCount
            );
        }
    }
}
