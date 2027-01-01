package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

@Component
public class RouteDbBacksourceLimiter {

    public static final String IN_FLIGHT_METRIC = "redirect.cache.db_backsource.in_flight";
    public static final String REQUESTS_METRIC = "redirect.cache.db_backsource.requests";
    public static final String RESULT_TAG = "result";

    private static final Logger log = LoggerFactory.getLogger(RouteDbBacksourceLimiter.class);
    private static final Permit NO_OP_PERMIT = () -> {
    };

    private final DbBacksourceLimiterProperties properties;
    private final Semaphore semaphore;
    private final long acquireTimeoutNanos;
    private final AtomicInteger inFlight = new AtomicInteger(0);

    private final Counter acquiredCounter;
    private final Counter rejectedCounter;
    private final Counter interruptedCounter;
    private final Counter bypassCounter;

    public RouteDbBacksourceLimiter(DbBacksourceLimiterProperties properties, MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.semaphore = new Semaphore(properties.maxConcurrent(), false);
        this.acquireTimeoutNanos = properties.acquireTimeout().toNanos();

        Gauge.builder(IN_FLIGHT_METRIC, this.inFlight, AtomicInteger::get)
                .description("Number of in-flight MySQL route backsource queries currently holding a limiter permit")
                .register(meterRegistry);

        this.acquiredCounter = registerRequestCounter(meterRegistry, "acquired");
        this.rejectedCounter = registerRequestCounter(meterRegistry, "rejected");
        this.interruptedCounter = registerRequestCounter(meterRegistry, "interrupted");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
    }

    public <T> T execute(Supplier<T> loader) {
        return execute(null, loader);
    }

    public <T> T execute(String shortCode, Supplier<T> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        Permit permit = tryAcquire(shortCode)
                .orElseThrow(() -> new RouteBacksourceOverloadedException(shortCode, properties.retryAfterSeconds()));
        try (permit) {
            return loader.get();
        }
    }

    public Optional<Permit> tryAcquire() {
        return tryAcquire(null);
    }

    public Optional<Permit> tryAcquire(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return Optional.of(NO_OP_PERMIT);
        }

        boolean acquired = semaphore.tryAcquire();
        if (!acquired && acquireTimeoutNanos > 0L) {
            try {
                acquired = semaphore.tryAcquire(acquireTimeoutNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                interruptedCounter.increment();
                log.warn(
                        "Interrupted while waiting for MySQL route backsource permit: shortCode={}, inFlight={}, maxConcurrent={}",
                        shortCode,
                        inFlight.get(),
                        properties.maxConcurrent()
                );
                return Optional.empty();
            }
        }

        if (!acquired) {
            rejectedCounter.increment();
            log.warn(
                    "MySQL route backsource concurrency limit reached: shortCode={}, inFlight={}, maxConcurrent={}, acquireTimeoutMs={}",
                    shortCode,
                    inFlight.get(),
                    properties.maxConcurrent(),
                    properties.acquireTimeout().toMillis()
            );
            return Optional.empty();
        }

        inFlight.incrementAndGet();
        acquiredCounter.increment();
        return Optional.of(new SemaphorePermit());
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    public int maxConcurrent() {
        return properties.maxConcurrent();
    }

    public int retryAfterSeconds() {
        return properties.retryAfterSeconds();
    }

    public int inFlight() {
        return inFlight.get();
    }

    public int availablePermits() {
        return semaphore.availablePermits();
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of MySQL route backsource concurrency limiter requests grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final class SemaphorePermit implements Permit {
        private final AtomicBoolean released = new AtomicBoolean(false);

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                inFlight.decrementAndGet();
                semaphore.release();
            }
        }
    }
}
