package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class OutboxRelayScheduler implements SmartLifecycle, AutoCloseable {
    public static final int RELAY_LIFECYCLE_PHASE = 0;
    public static final Duration DEFAULT_GAUGE_CACHE_TTL = Duration.ofSeconds(10);
    private static final long SHUTDOWN_DRAIN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);

    private enum DeliveryOutcome {
        NONE,
        PUBLISHED,
        RETRIED,
        DEAD
    }

    private final OutboxMapper mapper;
    private final Clock clock;
    private final ObjectMapper json;
    private final PolicyPublisher publisher;
    private final TransactionTemplate transaction;
    private final Counter published;
    private final Counter failed;
    private final Counter dead;
    private final long gaugeCacheTtlMillis;

    private final AtomicLong pendingCount = new AtomicLong();
    private final AtomicLong deadCount = new AtomicLong();
    private final AtomicBoolean refreshingCounts = new AtomicBoolean(false);
    private final Object countRefreshLock = new Object();
    private volatile long lastRefreshMillis;
    private volatile boolean countsInitialized;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private int inFlightDeliveries;

    public OutboxRelayScheduler(OutboxMapper mapper, Clock clock, ObjectMapper json, PolicyPublisher publisher,
                                PlatformTransactionManager manager, MeterRegistry metrics) {
        this(mapper, clock, json, publisher, manager, metrics, DEFAULT_GAUGE_CACHE_TTL);
    }

    @Autowired
    public OutboxRelayScheduler(OutboxMapper mapper, Clock clock, ObjectMapper json, PolicyPublisher publisher,
                                PlatformTransactionManager manager, MeterRegistry metrics,
                                @Value("${campaign.policy-sync.gauge-cache-ttl:10s}") Duration gaugeCacheTtl) {
        this.mapper = mapper;
        this.clock = clock;
        this.json = json;
        this.publisher = publisher;
        this.transaction = new TransactionTemplate(manager);
        // Avoid range locks blocking concurrent outbox inserts while the relay sends.
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        Duration effectiveTtl = gaugeCacheTtl == null ? DEFAULT_GAUGE_CACHE_TTL : gaugeCacheTtl;
        this.gaugeCacheTtlMillis = Math.max(0L, effectiveTtl.toMillis());
        metrics.gauge("campaign.outbox.pending", this, OutboxRelayScheduler::pendingGaugeValue);
        metrics.gauge("campaign.outbox.dead", this, OutboxRelayScheduler::deadGaugeValue);
        published = metrics.counter("campaign.outbox.delivery", "result", "published");
        failed = metrics.counter("campaign.outbox.delivery", "result", "failed");
        dead = metrics.counter("campaign.outbox.delivery", "result", "dead");
    }

    @Scheduled(fixedDelayString = "${campaign.policy-sync.poll-ms:1000}",
            initialDelayString = "${campaign.policy-sync.poll-ms:1000}")
    public void poll() {
        if (!accepting.get()) {
            return;
        }
        int processed = 0;
        // Scope a lock and transaction to one send, even during a downstream outage.
        for (int i = 0; i < 20; i++) {
            if (!accepting.get()) {
                break;
            }
            if (deliverOne(null) == DeliveryOutcome.NONE) {
                break;
            }
            processed++;
        }
        if (!accepting.get()) {
            return;
        }
        if (processed > 0) {
            refreshCountsSafe();
        } else {
            refreshCountsIfStale();
        }
    }

    public boolean deliver(String eventId) {
        DeliveryOutcome outcome = deliverOne(eventId);
        if ((outcome == DeliveryOutcome.PUBLISHED || outcome == DeliveryOutcome.DEAD) && accepting.get()) {
            refreshCountsSafe();
        }
        return outcome != DeliveryOutcome.NONE;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            accepting.set(true);
            running.set(true);
        }
        refreshCountsSafe();
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            accepting.set(false);
            running.set(false);
            long deadlineNanos = System.nanoTime() + SHUTDOWN_DRAIN_TIMEOUT_NANOS;
            while (inFlightDeliveries > 0) {
                long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remainingMillis <= 0) {
                    log.warn("OutboxRelayScheduler shutdown timed out with {} in-flight deliveries",
                            inFlightDeliveries);
                    break;
                }
                try {
                    lifecycleLock.wait(remainingMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    log.warn("OutboxRelayScheduler shutdown interrupted with {} in-flight deliveries",
                            inFlightDeliveries);
                    break;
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
        return RELAY_LIFECYCLE_PHASE;
    }

    private DeliveryOutcome deliverOne(String eventId) {
        synchronized (lifecycleLock) {
            if (!accepting.get()) {
                return DeliveryOutcome.NONE;
            }
            inFlightDeliveries++;
        }
        try {
            DeliveryOutcome outcome = transaction.execute(status -> {
                var events = mapper.lockDue(eventId, LocalDateTime.now(clock), 1);
                if (events.isEmpty()) {
                    return DeliveryOutcome.NONE;
                }
                var event = events.getFirst();
                try {
                    publisher.publish(json.readValue(event.payload(), BizPolicySyncMessage.class));
                } catch (Exception failure) {
                    if (failure instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    return recordFailure(event, failure) ? DeliveryOutcome.DEAD : DeliveryOutcome.RETRIED;
                }
                mapper.published(event.id());
                published.increment();
                return DeliveryOutcome.PUBLISHED;
            });
            return outcome == null ? DeliveryOutcome.NONE : outcome;
        } finally {
            synchronized (lifecycleLock) {
                inFlightDeliveries--;
                if (inFlightDeliveries == 0) {
                    lifecycleLock.notifyAll();
                }
            }
        }
    }

    private boolean recordFailure(OutboxMapper.Event event, Exception failure) {
        int attempt = event.retryCount() + 1;
        boolean exhausted = attempt >= event.maxRetries();
        long seconds = 1L << Math.min(attempt, 10);
        String error = failure.toString();
        mapper.failed(event.id(), exhausted ? "DEAD" : "PENDING", LocalDateTime.now(clock).plusSeconds(seconds),
                error.substring(0, Math.min(512, error.length())));
        failed.increment();
        if (exhausted) {
            dead.increment();
            log.error("Policy event {} is DEAD after {} attempts", event.eventId(), attempt, failure);
        } else {
            log.warn("Retrying policy event {} after {} seconds", event.eventId(), seconds, failure);
        }
        return exhausted;
    }

    private double pendingGaugeValue() {
        refreshCountsIfStale();
        return pendingCount.get();
    }

    private double deadGaugeValue() {
        refreshCountsIfStale();
        return deadCount.get();
    }

    private void refreshCountsIfStale() {
        if (isCacheFresh()) {
            return;
        }
        if (!refreshingCounts.compareAndSet(false, true)) {
            return;
        }
        try {
            synchronized (countRefreshLock) {
                if (isCacheFresh()) {
                    return;
                }
                refreshCountsInternal();
            }
        } catch (RuntimeException failure) {
            if (gaugeCacheTtlMillis > 0) {
                lastRefreshMillis = clock.millis();
                countsInitialized = true;
            }
            log.warn("Failed to refresh outbox gauge counts; serving cached values", failure);
        } finally {
            refreshingCounts.set(false);
        }
    }

    private boolean isCacheFresh() {
        if (gaugeCacheTtlMillis <= 0 || !countsInitialized) {
            return false;
        }
        long elapsed = clock.millis() - lastRefreshMillis;
        return elapsed >= 0 && elapsed < gaugeCacheTtlMillis;
    }

    private void refreshCountsSafe() {
        synchronized (countRefreshLock) {
            try {
                refreshCountsInternal();
            } catch (RuntimeException failure) {
                log.warn("Failed to refresh outbox gauge counts; keeping cached values", failure);
            }
        }
    }

    private void refreshCountsInternal() {
        long pending = mapper.count("PENDING");
        long deadTotal = mapper.count("DEAD");
        pendingCount.set(pending);
        deadCount.set(deadTotal);
        lastRefreshMillis = clock.millis();
        countsInitialized = true;
    }
}
