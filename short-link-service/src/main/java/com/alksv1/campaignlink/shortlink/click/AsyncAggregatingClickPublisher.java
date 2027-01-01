package com.alksv1.campaignlink.shortlink.click;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import com.alksv1.campaignlink.common.util.UserAgentParser;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

@Service
@ConditionalOnProperty(
        prefix = "short-link.click-events",
        name = "mode",
        havingValue = "rocketmq"
)
public class AsyncAggregatingClickPublisher implements ClickStatsEventPublisher, SmartLifecycle, AutoCloseable {

    public static final String EVENTS_METRIC = "short_link.click_events.events";
    public static final String FLUSHES_METRIC = "short_link.click_events.flushes";
    public static final String QUEUE_SIZE_METRIC = "short_link.click_events.queue.size";
    public static final String RESULT_TAG = "result";
    public static final String WORKER_THREAD_NAME = "click-stats-aggregator";

    private static final Logger log = LoggerFactory.getLogger(AsyncAggregatingClickPublisher.class);
    private static final long LOG_THROTTLE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_DRAIN_CHUNK_SIZE = 1024;

    private final ClickEventsProperties properties;
    private final ClickStatsBatchDispatcher batchDispatcher;
    private final ClickEventsDegradationController degradationController;
    private final Clock clock;
    private final ArrayBlockingQueue<QueuedClickEvent> queue;
    private final AtomicInteger approximateQueueSize = new AtomicInteger(0);

    private final Counter enqueuedCounter;
    private final Counter droppedQueueFullCounter;
    private final Counter droppedShutdownCounter;
    private final Counter droppedDegradedCounter;
    private final Counter droppedMalformedCounter;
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

    public AsyncAggregatingClickPublisher(
            ClickEventsProperties properties,
            ClickStatsBatchDispatcher batchDispatcher,
            ClickEventsDegradationController degradationController,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.batchDispatcher = Objects.requireNonNull(batchDispatcher, "batchDispatcher must not be null");
        this.degradationController = Objects.requireNonNull(degradationController, "degradationController must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.queue = new ArrayBlockingQueue<>(properties.queueCapacity());

        this.enqueuedCounter = registerEventsCounter(meterRegistry, "enqueued");
        this.droppedQueueFullCounter = registerEventsCounter(meterRegistry, "dropped_queue_full");
        this.droppedShutdownCounter = registerEventsCounter(meterRegistry, "dropped_shutdown");
        this.droppedDegradedCounter = registerEventsCounter(meterRegistry, "dropped_degraded");
        this.droppedMalformedCounter = registerEventsCounter(meterRegistry, "dropped_malformed");
        this.flushSuccessCounter = registerFlushesCounter(meterRegistry, "success");
        this.flushFailedCounter = registerFlushesCounter(meterRegistry, "failed");
        Gauge.builder(QUEUE_SIZE_METRIC, this.approximateQueueSize, value -> Math.max(0, value.get()))
                .description("Approximate number of click events queued in the async pre-aggregating publisher")
                .register(meterRegistry);
    }

    @Override
    public void recordClick(ClickEventCommand command) {
        if (command == null) {
            droppedMalformedCounter.increment();
            log.warn("Ignoring null click event command");
            return;
        }
        String appId = normalizeBounded(command.appId(), ClickStatsBatchMessage.MAX_ID_LENGTH);
        String bizType = normalizeBounded(command.bizType(), ClickStatsBatchMessage.MAX_ID_LENGTH);
        String bizId = normalizeBounded(command.bizId(), ClickStatsBucketItem.MAX_BIZ_ID_LENGTH);
        String shortCode = normalizeBounded(command.shortCode(), ClickStatsBucketItem.MAX_SHORT_CODE_LENGTH);
        if (appId.isBlank() || bizType.isBlank() || bizId.isBlank() || shortCode.isBlank()) {
            droppedMalformedCounter.increment();
            log.warn(
                    "Ignoring malformed click event command: appId={}, bizType={}, bizId={}, shortCode={}",
                    command.appId(),
                    command.bizType(),
                    command.bizId(),
                    command.shortCode()
            );
            return;
        }
        if (!accepting.get()) {
            droppedShutdownCounter.increment();
            return;
        }

        int approxSize = queueSize();
        ClickEventsDegradationLevel level = degradationController.evaluate(approxSize, properties.queueCapacity());
        if (level == ClickEventsDegradationLevel.SHEDDING) {
            droppedDegradedCounter.increment();
            logDegradedShedThrottled(command, approxSize);
            return;
        }

        LocalDateTime explicitClickedAt = command.clickedAt();
        Instant fallbackClickedInstant = explicitClickedAt == null ? clock.instant() : null;
        QueuedClickEvent event = new QueuedClickEvent(
                appId,
                bizType,
                bizId,
                shortCode,
                command.userAgent(),
                explicitClickedAt,
                fallbackClickedInstant
        );

        if (!queue.offer(event)) {
            droppedQueueFullCounter.increment();
            logQueueFullThrottled(command);
            return;
        }
        approximateQueueSize.incrementAndGet();

        if (!accepting.get() && workerExited && queue.remove(event)) {
            approximateQueueSize.decrementAndGet();
            droppedShutdownCounter.increment();
            return;
        }
        enqueuedCounter.increment();
    }

    public void flushNow() {
        flushNow(properties.shutdownTimeout());
    }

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
                    throw new IllegalStateException("Interrupted while waiting for publisher shutdown drain", interruptedException);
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
            throw new IllegalStateException("Interrupted while waiting for async click publisher flush", interruptedException);
        } catch (TimeoutException timeoutException) {
            throw new IllegalStateException(
                    "Timed out after " + timeoutMillis + "ms waiting for async click publisher flush",
                    timeoutException
            );
        } catch (ExecutionException executionException) {
            throw new IllegalStateException("Unexpected error waiting for async click publisher flush", executionException.getCause());
        }
    }

    public int queueSize() {
        return Math.max(0, approximateQueueSize.get());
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
                    log.warn("Async click publisher shutdown interrupted: remainingQueueSize={}", queueSize(), interruptedException);
                    return;
                }
                if (activeWorker.isAlive()) {
                    log.warn(
                            "Async click publisher shutdown timed out with queued events remaining: shutdownTimeout={}, remainingQueueSize={}",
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
        return 0;
    }

    private void runAggregatorLoop() {
        final long flushIntervalNanos = properties.flushInterval().toNanos();
        final int maxBatchEvents = properties.maxBatchEvents();
        final int maxBatchBuckets = properties.maxBatchBuckets();
        final int drainChunkSize = Math.min(maxBatchEvents, MAX_DRAIN_CHUNK_SIZE);

        PendingBatchState batchState = new PendingBatchState();
        List<QueuedClickEvent> drainBuffer = new ArrayList<>(drainChunkSize);

        try {
            while (running.get() || !queue.isEmpty() || !batchState.isEmpty() || !pendingFlushWaiters.isEmpty()) {
                List<CompletableFuture<Void>> flushWaiters = pollAllFlushWaiters();
                if (!flushWaiters.isEmpty()) {
                    int targetDrain = queue.size();
                    int drainedTotal = 0;
                    while (drainedTotal < targetDrain) {
                        int limit = Math.min(drainChunkSize, targetDrain - drainedTotal);
                        drainBuffer.clear();
                        int drained = drainQueue(drainBuffer, limit);
                        if (drained == 0) {
                            break;
                        }
                        drainedTotal += drained;
                        processDrainedEvents(drainBuffer, drained, batchState, maxBatchEvents, maxBatchBuckets);
                    }
                    flushPendingIfNotEmpty(batchState);
                    degradationController.evaluate(queueSize(), properties.queueCapacity());
                    completeWaiters(flushWaiters);
                    continue;
                }

                if (!running.get()) {
                    drainBuffer.clear();
                    int drained = drainQueue(drainBuffer, drainChunkSize);
                    if (drained > 0) {
                        processDrainedEvents(drainBuffer, drained, batchState, maxBatchEvents, maxBatchBuckets);
                        continue;
                    }
                    flushPendingIfNotEmpty(batchState);
                    continue;
                }

                long waitNanos;
                if (batchState.isEmpty()) {
                    waitNanos = flushIntervalNanos;
                } else {
                    long elapsedNanos = System.nanoTime() - batchState.windowStartNanos;
                    if (elapsedNanos >= flushIntervalNanos) {
                        flushPendingIfNotEmpty(batchState);
                        continue;
                    }
                    waitNanos = flushIntervalNanos - elapsedNanos;
                }

                QueuedClickEvent first = pollNextEvent(waitNanos);
                if (first != null) {
                    processSingleEvent(first, batchState, maxBatchEvents, maxBatchBuckets);
                    drainBuffer.clear();
                    int drained = drainQueue(drainBuffer, drainChunkSize);
                    processDrainedEvents(drainBuffer, drained, batchState, maxBatchEvents, maxBatchBuckets);
                }

                if (!batchState.isEmpty() && (System.nanoTime() - batchState.windowStartNanos) >= flushIntervalNanos) {
                    flushPendingIfNotEmpty(batchState);
                }

                degradationController.evaluate(queueSize(), properties.queueCapacity());
            }
        } finally {
            running.set(false);
            workerExited = true;
            completeWaiters(pollAllFlushWaiters());
        }
    }

    private void processDrainedEvents(
            List<QueuedClickEvent> events,
            int count,
            PendingBatchState batchState,
            int maxBatchEvents,
            int maxBatchBuckets
    ) {
        for (int i = 0; i < count; i++) {
            processSingleEvent(events.get(i), batchState, maxBatchEvents, maxBatchBuckets);
        }
    }

    private void processSingleEvent(
            QueuedClickEvent event,
            PendingBatchState batchState,
            int maxBatchEvents,
            int maxBatchBuckets
    ) {
        try {
            if (batchState.isEmpty()) {
                batchState.windowStartNanos = System.nanoTime();
            }
            aggregateEvent(event, batchState.pendingMap);
            batchState.bufferedEvents++;
        } catch (RuntimeException exception) {
            droppedMalformedCounter.increment();
            log.warn(
                    "Failed to aggregate malformed click event; skipped: appId={}, bizType={}, bizId={}, shortCode={}",
                    event.appId(),
                    event.bizType(),
                    event.bizId(),
                    event.shortCode(),
                    exception
            );
            return;
        }
        if (batchState.bufferedEvents >= maxBatchEvents || batchState.pendingMap.size() >= maxBatchBuckets) {
            flushPendingIfNotEmpty(batchState);
        }
    }

    private void flushPendingIfNotEmpty(PendingBatchState batchState) {
        if (!batchState.isEmpty()) {
            flushPending(batchState.pendingMap);
            batchState.bufferedEvents = 0;
        }
    }

    private int drainQueue(List<QueuedClickEvent> target, int maxElements) {
        int drained = queue.drainTo(target, maxElements);
        if (drained > 0) {
            approximateQueueSize.addAndGet(-drained);
        }
        return drained;
    }

    private QueuedClickEvent pollNextEvent(long waitNanos) {
        interruptLock.lock();
        try {
            if (!running.get() || !pendingFlushWaiters.isEmpty()) {
                QueuedClickEvent event = queue.poll();
                if (event != null) {
                    approximateQueueSize.decrementAndGet();
                }
                return event;
            }
            polling = true;
        } finally {
            interruptLock.unlock();
        }
        try {
            QueuedClickEvent event = queue.poll(waitNanos, TimeUnit.NANOSECONDS);
            if (event != null) {
                approximateQueueSize.decrementAndGet();
            }
            return event;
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

    private void aggregateEvent(QueuedClickEvent event, Map<BucketKey, Long> pendingMap) {
        LocalDateTime statMinute = event.explicitClickedAt() != null
                ? event.explicitClickedAt().truncatedTo(ChronoUnit.MINUTES)
                : LocalDateTime.ofInstant(event.fallbackClickedInstant(), clock.getZone())
                        .truncatedTo(ChronoUnit.MINUTES);
        UserAgentParser.ParsedUserAgent parsedUa = UserAgentParser.parse(event.userAgent());

        BucketKey key = new BucketKey(
                event.appId(),
                event.bizType(),
                event.bizId(),
                event.shortCode(),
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
        Map<BatchScope, List<ClickStatsBucketItem>> groupedByScope = new LinkedHashMap<>();
        try {
            for (Map.Entry<BucketKey, Long> entry : pendingMap.entrySet()) {
                long clickCount = entry.getValue();
                BucketKey key = entry.getKey();
                try {
                    ClickStatsBucketItem item = key.toBucketItem(clickCount);
                    groupedByScope
                            .computeIfAbsent(new BatchScope(key.appId(), key.bizType()), ignored -> new ArrayList<>())
                            .add(item);
                } catch (RuntimeException exception) {
                    droppedMalformedCounter.increment();
                    log.warn("Failed to build click stats bucket item; skipped: key={}, clickCount={}", key, clickCount, exception);
                }
            }
        } finally {
            pendingMap.clear();
        }
        if (groupedByScope.isEmpty()) {
            return;
        }

        Instant emittedAt = clock.instant();
        for (Map.Entry<BatchScope, List<ClickStatsBucketItem>> scopeEntry : groupedByScope.entrySet()) {
            BatchScope scope = scopeEntry.getKey();
            List<ClickStatsBucketItem> items = scopeEntry.getValue();
            String batchId = UUID.randomUUID().toString();
            ClickStatsBatchMessage message = new ClickStatsBatchMessage(
                    batchId,
                    scope.appId(),
                    scope.bizType(),
                    emittedAt,
                    items
            );
            try {
                batchDispatcher.dispatch(message);
                flushSuccessCounter.increment();
                degradationController.recordDispatchSuccess(queueSize(), properties.queueCapacity());
            } catch (RuntimeException exception) {
                flushFailedCounter.increment();
                degradationController.recordDispatchFailure(queueSize(), properties.queueCapacity());
                log.warn(
                        "Failed to dispatch click stats batch; isolated to keep aggregator running: batchId={}, appId={}, bizType={}, itemCount={}",
                        batchId,
                        scope.appId(),
                        scope.bizType(),
                        items.size(),
                        exception
                );
            }
        }
    }

    private void logQueueFullThrottled(ClickEventCommand command) {
        long now = System.nanoTime();
        long previous = lastQueueFullLogNanos.get();
        if (now - previous >= LOG_THROTTLE_INTERVAL_NANOS
                && lastQueueFullLogNanos.compareAndSet(previous, now)) {
            long suppressed = suppressedQueueFullLogs.getAndSet(0L);
            log.warn(
                    "Async click publisher queue full; dropping click event to protect 302 latency: queueCapacity={}, suppressedSinceLastLog={}, shortCode={}",
                    properties.queueCapacity(),
                    suppressed,
                    command.shortCode()
            );
        } else {
            suppressedQueueFullLogs.incrementAndGet();
        }
    }

    private void logDegradedShedThrottled(ClickEventCommand command, int approxSize) {
        long now = System.nanoTime();
        long previous = lastDegradedLogNanos.get();
        if (now - previous >= LOG_THROTTLE_INTERVAL_NANOS
                && lastDegradedLogNanos.compareAndSet(previous, now)) {
            long suppressed = suppressedDegradedLogs.getAndSet(0L);
            log.warn(
                    "Click events publisher in SHEDDING state; dropping click event to protect 302 latency: queueSize={}, queueCapacity={}, suppressedSinceLastLog={}, shortCode={}",
                    approxSize,
                    properties.queueCapacity(),
                    suppressed,
                    command.shortCode()
            );
        } else {
            suppressedDegradedLogs.incrementAndGet();
        }
    }

    private static String normalizeBounded(String raw, int maxLength) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() <= maxLength) {
            return trimmed;
        }
        int endIndex = maxLength;
        if (Character.isHighSurrogate(trimmed.charAt(endIndex - 1))) {
            endIndex--;
        }
        return trimmed.substring(0, endIndex).trim();
    }

    private static Counter registerEventsCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(EVENTS_METRIC)
                .description("Number of click events processed by the async pre-aggregating publisher")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerFlushesCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(FLUSHES_METRIC)
                .description("Number of async click stats batch flushes grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static final class PendingBatchState {
        private final Map<BucketKey, Long> pendingMap = new HashMap<>();
        private int bufferedEvents;
        private long windowStartNanos;

        private boolean isEmpty() {
            return pendingMap.isEmpty();
        }
    }

    private record BatchScope(String appId, String bizType) {
    }

    private record QueuedClickEvent(
            String appId,
            String bizType,
            String bizId,
            String shortCode,
            String userAgent,
            LocalDateTime explicitClickedAt,
            Instant fallbackClickedInstant
    ) {
    }

    private record BucketKey(
            String appId,
            String bizType,
            String bizId,
            String shortCode,
            LocalDateTime statMinute,
            String deviceType,
            String browserType
    ) {
        ClickStatsBucketItem toBucketItem(long clickCount) {
            return new ClickStatsBucketItem(
                    shortCode,
                    bizId,
                    statMinute,
                    deviceType,
                    browserType,
                    clickCount
            );
        }
    }
}
