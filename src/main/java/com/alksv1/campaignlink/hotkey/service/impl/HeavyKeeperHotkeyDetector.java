package com.alksv1.campaignlink.hotkey.service.impl;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.hotkey.support.HeavyKeeperSketch;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于非阻塞有界 MPSC 队列与单后台线程封闭 {@link HeavyKeeperSketch} 的实时热点探测服务。
 *
 * <p>核心设计：
 * <ol>
 *   <li>热路径 {@link #recordAccess(String)} 零锁、零阻塞，支持 1-in-N 步长采样并在队列满时通过
 *       5 秒无锁 CAS 限频告警后直接丢弃样本，绝不影响 302 跳转延迟；</li>
 *   <li>单一守护线程 {@value #WORKER_THREAD_NAME} 批量排空采样队列写入线程封闭的 HeavyKeeper 草图，
 *       按 {@link HotkeyProperties#halfLifeInterval()} 周期执行全局半衰期衰减，并原子切换不可变
 *       {@link HotkeySnapshot} 供并发读路径无锁读取；</li>
 *   <li>实现 {@link SmartLifecycle}（phase {@code -50}），禁用时 {@link #start()} 直接空操作不拉起后台线程。</li>
 * </ol></p>
 */
@Service
public class HeavyKeeperHotkeyDetector implements HotkeyDetector, SmartLifecycle, AutoCloseable {

    public static final String SAMPLES_METRIC = "campaignlink.hotkey.samples";
    public static final String DECAYS_METRIC = "campaignlink.hotkey.decays";
    public static final String QUEUE_SIZE_METRIC = "campaignlink.hotkey.queue.size";
    public static final String TRACKED_COUNT_METRIC = "campaignlink.hotkey.tracked.count";
    public static final String TOP1_COUNT_METRIC = "campaignlink.hotkey.top1.count";
    public static final String RESULT_TAG = "result";
    public static final String WORKER_THREAD_NAME = "hotkey-detector";

    private static final Logger log = LoggerFactory.getLogger(HeavyKeeperHotkeyDetector.class);
    private static final long LOG_THROTTLE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final int MAX_DRAIN_CHUNK_SIZE = 1024;
    private static final long MAX_DECAY_CYCLES_PER_TICK = 64L;
    private static final long PROMOTION_RECONCILE_POLL_CAP_MILLIS = 1000L;

    private final HotkeyProperties properties;
    private final HotkeyPromotionManager promotionManager;
    private final Clock clock;
    private final ArrayBlockingQueue<String> queue;
    private final HeavyKeeperSketch sketch;

    private final Counter enqueuedCounter;
    private final Counter droppedQueueFullCounter;
    private final Counter droppedShutdownCounter;
    private final Counter skippedSamplingCounter;
    private final Counter decaysCounter;

    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong sampleCounter = new AtomicLong(0L);
    private final AtomicLong lastQueueFullLogNanos = new AtomicLong(System.nanoTime() - LOG_THROTTLE_INTERVAL_NANOS);
    private final AtomicLong suppressedQueueFullLogs = new AtomicLong(0L);

    private final Object lifecycleLock = new Object();
    private final ReentrantLock interruptLock = new ReentrantLock();
    private final ConcurrentLinkedQueue<CompletableFuture<Void>> pendingFlushWaiters = new ConcurrentLinkedQueue<>();

    private volatile HotkeySnapshot snapshot = HotkeySnapshot.EMPTY;
    private volatile boolean polling;
    private volatile boolean workerExited;
    private volatile Thread workerThread;
    private volatile long initialDecayAnchorMillis;

    @Autowired
    public HeavyKeeperHotkeyDetector(
            HotkeyProperties properties,
            HotkeyPromotionManager promotionManager,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this(properties, promotionManager, meterRegistry, clock, HeavyKeeperSketch.DEFAULT_PRNG_SEED);
    }

    public HeavyKeeperHotkeyDetector(
            HotkeyProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this(properties, null, meterRegistry, clock, HeavyKeeperSketch.DEFAULT_PRNG_SEED);
    }

    public HeavyKeeperHotkeyDetector(
            HotkeyProperties properties,
            MeterRegistry meterRegistry,
            Clock clock,
            long prngSeed
    ) {
        this(properties, null, meterRegistry, clock, prngSeed);
    }

    public HeavyKeeperHotkeyDetector(
            HotkeyProperties properties,
            HotkeyPromotionManager promotionManager,
            MeterRegistry meterRegistry,
            Clock clock,
            long prngSeed
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.promotionManager = promotionManager;
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.queue = new ArrayBlockingQueue<>(properties.sampleQueueCapacity());
        this.sketch = new HeavyKeeperSketch(
                properties.depth(),
                properties.width(),
                properties.topK(),
                properties.decayBase(),
                prngSeed
        );
        this.initialDecayAnchorMillis = clock.millis();

        // 构造期预注册全部指标与标签组合，确保 /actuator/metrics 立即可见
        this.enqueuedCounter = registerSamplesCounter(meterRegistry, "enqueued");
        this.droppedQueueFullCounter = registerSamplesCounter(meterRegistry, "dropped_queue_full");
        this.droppedShutdownCounter = registerSamplesCounter(meterRegistry, "dropped_shutdown");
        this.skippedSamplingCounter = registerSamplesCounter(meterRegistry, "skipped_sampling");
        this.decaysCounter = Counter.builder(DECAYS_METRIC)
                .description("Number of periodic half-life decay cycles executed by the HeavyKeeper detector")
                .register(meterRegistry);
        Gauge.builder(QUEUE_SIZE_METRIC, this.queue, ArrayBlockingQueue::size)
                .description("Current number of hotkey samples queued for background processing")
                .register(meterRegistry);
        Gauge.builder(TRACKED_COUNT_METRIC, this, detector -> detector.snapshot.orderedEntries().size())
                .description("Current number of hotkeys tracked in the HeavyKeeper Top-K snapshot")
                .register(meterRegistry);
        Gauge.builder(TOP1_COUNT_METRIC, this, detector -> detector.snapshot.top1Count())
                .description("Estimated access count of the current top-1 hotkey")
                .register(meterRegistry);
    }

    @Override
    public void recordAccess(String shortCode) {
        if (!properties.enabled() || shortCode == null || shortCode.isBlank()) {
            return;
        }
        if (!accepting.get()) {
            droppedShutdownCounter.increment();
            return;
        }

        int sampleRate = properties.sampleRate();
        if (sampleRate > 1) {
            long seq = sampleCounter.incrementAndGet();
            if (Long.remainderUnsigned(seq, sampleRate) != 0L) {
                skippedSamplingCounter.increment();
                return;
            }
        }

        if (!queue.offer(shortCode)) {
            droppedQueueFullCounter.increment();
            logQueueFullThrottled(shortCode);
            return;
        }

        // 并发停机保护：若停机线程在 offer 完成前已结束排空并退出，移除遗留样本并归类为 dropped_shutdown
        if (!accepting.get() && workerExited && queue.remove(shortCode)) {
            droppedShutdownCounter.increment();
            return;
        }
        enqueuedCounter.increment();
    }

    @Override
    public List<HotkeyEntry> topK() {
        return snapshot.orderedEntries();
    }

    @Override
    public List<HotkeyEntry> topK(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
        if (limit == 0) {
            return List.of();
        }
        List<HotkeyEntry> entries = snapshot.orderedEntries();
        if (limit >= entries.size()) {
            return entries;
        }
        return List.copyOf(entries.subList(0, limit));
    }

    @Override
    public long estimateCount(String shortCode) {
        if (shortCode == null || shortCode.isBlank()) {
            return 0L;
        }
        return snapshot.countByKey().getOrDefault(shortCode, 0L);
    }

    @Override
    public void flushNow() {
        flushNow(properties.shutdownTimeout());
    }

    @Override
    public void flushNow(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (!properties.enabled()) {
            return;
        }
        long timeoutMillis = Math.max(1L, timeout.toMillis());
        if (!running.get()) {
            Thread activeWorker = this.workerThread;
            if (activeWorker != null && activeWorker.isAlive()) {
                try {
                    activeWorker.join(timeoutMillis);
                } catch (InterruptedException interruptedException) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting for hotkey detector shutdown drain", interruptedException);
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
            throw new IllegalStateException("Interrupted while waiting for hotkey detector flush", interruptedException);
        } catch (TimeoutException timeoutException) {
            throw new IllegalStateException(
                    "Timed out after " + timeoutMillis + "ms waiting for hotkey detector flush",
                    timeoutException
            );
        } catch (ExecutionException executionException) {
            throw new IllegalStateException("Unexpected error waiting for hotkey detector flush", executionException.getCause());
        }
    }

    public int queueSize() {
        return queue.size();
    }

    public int queueCapacity() {
        return properties.sampleQueueCapacity();
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (!properties.enabled() || running.get()) {
                return;
            }
            accepting.set(true);
            workerExited = false;
            initialDecayAnchorMillis = clock.millis();
            running.set(true);
            Thread thread = new Thread(this::runDetectorLoop, WORKER_THREAD_NAME);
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
                            "热点探测器关闭等待被中断: remainingQueueSize={}",
                            queue.size(),
                            interruptedException
                    );
                    return;
                }
                if (activeWorker.isAlive()) {
                    log.warn(
                            "热点探测器关闭等待超时，仍有未排空采样事件: shutdownTimeout={}, remainingQueueSize={}",
                            properties.shutdownTimeout(),
                            queue.size()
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
        return -50;
    }

    private void runDetectorLoop() {
        final long halfLifeMillis = Math.max(1L, properties.halfLifeInterval().toMillis());
        final long sampleWeight = properties.sampleRate();
        final List<String> drainBuffer = new ArrayList<>(MAX_DRAIN_CHUNK_SIZE);
        long lastDecayMillis = this.initialDecayAnchorMillis;

        try {
            while (running.get() || !queue.isEmpty() || !pendingFlushWaiters.isEmpty()) {
                List<CompletableFuture<Void>> flushWaiters = pollAllFlushWaiters();
                if (!flushWaiters.isEmpty()) {
                    boolean dirty = drainQueuedSamples(drainBuffer, queue.size(), sampleWeight);
                    DecayResult decayResult = applyDueDecays(lastDecayMillis, halfLifeMillis);
                    lastDecayMillis = decayResult.nextAnchorMillis();
                    if (dirty || decayResult.decayed()) {
                        publishSnapshot();
                    } else {
                        reconcilePromotion(this.snapshot.orderedEntries());
                    }
                    completeWaiters(flushWaiters);
                    continue;
                }

                if (!running.get()) {
                    boolean dirty = drainQueuedSamples(drainBuffer, MAX_DRAIN_CHUNK_SIZE, sampleWeight);
                    if (dirty) {
                        publishSnapshot();
                    }
                    continue;
                }

                DecayResult prePollDecay = applyDueDecays(lastDecayMillis, halfLifeMillis);
                lastDecayMillis = prePollDecay.nextAnchorMillis();
                if (prePollDecay.decayed()) {
                    publishSnapshot();
                }

                long elapsedMillis = Math.max(0L, clock.millis() - lastDecayMillis);
                long waitMillis = Math.max(1L, halfLifeMillis - elapsedMillis);
                if (hasTrackedPromotionKeys()) {
                    waitMillis = Math.min(waitMillis, PROMOTION_RECONCILE_POLL_CAP_MILLIS);
                }
                String first = pollNextSample(TimeUnit.MILLISECONDS.toNanos(waitMillis));

                boolean dirty = false;
                if (first != null) {
                    sketch.add(first, sampleWeight);
                    dirty = true;
                    if (drainQueuedSamples(drainBuffer, MAX_DRAIN_CHUNK_SIZE, sampleWeight)) {
                        dirty = true;
                    }
                }

                DecayResult postPollDecay = applyDueDecays(lastDecayMillis, halfLifeMillis);
                lastDecayMillis = postPollDecay.nextAnchorMillis();
                if (postPollDecay.decayed()) {
                    dirty = true;
                }

                if (dirty) {
                    publishSnapshot();
                } else if (hasTrackedPromotionKeys()) {
                    reconcilePromotion(this.snapshot.orderedEntries());
                }
            }
        } finally {
            workerExited = true;
            completeWaiters(pollAllFlushWaiters());
        }
    }

    private boolean drainQueuedSamples(List<String> drainBuffer, int maxSamples, long sampleWeight) {
        int drainedTotal = 0;
        boolean dirty = false;
        while (drainedTotal < maxSamples) {
            int limit = Math.min(MAX_DRAIN_CHUNK_SIZE, maxSamples - drainedTotal);
            drainBuffer.clear();
            int drained = queue.drainTo(drainBuffer, limit);
            if (drained == 0) {
                break;
            }
            drainedTotal += drained;
            for (int i = 0; i < drained; i++) {
                sketch.add(drainBuffer.get(i), sampleWeight);
            }
            dirty = true;
        }
        return dirty;
    }

    private DecayResult applyDueDecays(long lastDecayMillis, long halfLifeMillis) {
        long nowMillis = clock.millis();
        if (nowMillis < lastDecayMillis) {
            return new DecayResult(nowMillis, false);
        }
        long elapsedMillis = nowMillis - lastDecayMillis;
        if (elapsedMillis < halfLifeMillis) {
            return new DecayResult(lastDecayMillis, false);
        }
        long cycles = elapsedMillis / halfLifeMillis;
        long effectiveCycles = Math.min(cycles, MAX_DECAY_CYCLES_PER_TICK);
        for (long c = 0L; c < effectiveCycles; c++) {
            sketch.decayAll();
            decaysCounter.increment();
        }
        long nextAnchor = lastDecayMillis + (cycles * halfLifeMillis);
        return new DecayResult(nextAnchor, true);
    }

    private void publishSnapshot() {
        HotkeySnapshot next = HotkeySnapshot.from(sketch.snapshotTopK());
        this.snapshot = next;
        reconcilePromotion(next.orderedEntries());
    }

    private void reconcilePromotion(List<HotkeyEntry> orderedEntries) {
        if (promotionManager == null) {
            return;
        }
        promotionManager.reconcile(orderedEntries);
    }

    private boolean hasTrackedPromotionKeys() {
        return promotionManager != null
                && (promotionManager.activeHotCount() > 0 || promotionManager.coolingCount() > 0);
    }

    private String pollNextSample(long waitNanos) {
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

    private void logQueueFullThrottled(String shortCode) {
        long now = System.nanoTime();
        long previous = lastQueueFullLogNanos.get();
        if (now - previous >= LOG_THROTTLE_INTERVAL_NANOS
                && lastQueueFullLogNanos.compareAndSet(previous, now)) {
            long suppressed = suppressedQueueFullLogs.getAndSet(0L);
            log.warn(
                    "热点采样队列已满，已丢弃当前热点采样以保护 302 跳转延迟: queueCapacity={}, suppressedSinceLastLog={}, shortCode={}",
                    properties.sampleQueueCapacity(),
                    suppressed,
                    shortCode
            );
        } else {
            suppressedQueueFullLogs.incrementAndGet();
        }
    }

    private static Counter registerSamplesCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(SAMPLES_METRIC)
                .description("Number of hotkey access samples processed by the HeavyKeeper detector grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private record DecayResult(long nextAnchorMillis, boolean decayed) {
    }

    private record HotkeySnapshot(
            List<HotkeyEntry> orderedEntries,
            Map<String, Long> countByKey,
            long top1Count
    ) {
        private static final HotkeySnapshot EMPTY = new HotkeySnapshot(List.of(), Map.of(), 0L);

        private static HotkeySnapshot from(List<HotkeyEntry> orderedEntries) {
            if (orderedEntries.isEmpty()) {
                return EMPTY;
            }
            Map<String, Long> byKey = HashMap.newHashMap(orderedEntries.size());
            for (HotkeyEntry entry : orderedEntries) {
                byKey.put(entry.key(), entry.estimatedCount());
            }
            return new HotkeySnapshot(
                    orderedEntries,
                    Map.copyOf(byKey),
                    orderedEntries.get(0).estimatedCount()
            );
        }
    }
}
