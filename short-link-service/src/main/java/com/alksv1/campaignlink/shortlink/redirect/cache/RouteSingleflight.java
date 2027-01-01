package com.alksv1.campaignlink.shortlink.redirect.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

@Component
public class RouteSingleflight {

    public static final String REQUESTS_METRIC = "redirect.cache.singleflight.requests";
    public static final String INFLIGHT_METRIC = "redirect.cache.singleflight.inflight";
    public static final String RESULT_TAG = "result";

    private record FlightKey(String shortCode, long generation) {}

    private final SingleflightProperties properties;
    private final ConcurrentHashMap<FlightKey, CompletableFuture<RouteSnapshot>> inFlight = new ConcurrentHashMap<>();
    private final Counter leaderCounter;
    private final Counter coalescedCounter;
    private final Counter bypassCounter;

    public RouteSingleflight(SingleflightProperties properties, MeterRegistry meterRegistry) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.leaderCounter = registerRequestCounter(meterRegistry, "leader");
        this.coalescedCounter = registerRequestCounter(meterRegistry, "coalesced");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        Gauge.builder(INFLIGHT_METRIC, this.inFlight, ConcurrentHashMap::size)
                .description("Number of in-flight route loads across short codes and invalidation generations")
                .register(meterRegistry);
    }

    public RouteSnapshot execute(String shortCode, Supplier<RouteSnapshot> loader) {
        return execute(shortCode, 0L, loader);
    }

    public RouteSnapshot execute(String shortCode, long generation, Supplier<RouteSnapshot> loader) {
        Objects.requireNonNull(loader, "loader must not be null");

        if (!properties.enabled()) {
            bypassCounter.increment();
            return loader.get();
        }
        if (shortCode == null || shortCode.isBlank()) {
            return loader.get();
        }

        // A previous generation can still complete for its original callers after invalidation.
        FlightKey key = new FlightKey(shortCode, generation);
        CompletableFuture<RouteSnapshot> created = new CompletableFuture<>();
        CompletableFuture<RouteSnapshot> existing = inFlight.putIfAbsent(key, created);
        if (existing == null) {
            leaderCounter.increment();
            return executeAsLeader(key, loader, created);
        }

        coalescedCounter.increment();
        return awaitLeader(shortCode, existing);
    }

    private RouteSnapshot executeAsLeader(
            FlightKey key,
            Supplier<RouteSnapshot> loader,
            CompletableFuture<RouteSnapshot> created
    ) {
        RouteSnapshot result = null;
        Throwable failure = null;
        try {
            result = loader.get();
            return result;
        } catch (Throwable throwable) {
            failure = throwable;
            throw rethrowUnchecked(key.shortCode(), throwable);
        } finally {
            inFlight.remove(key, created);
            if (failure != null) {
                created.completeExceptionally(failure);
            } else {
                created.complete(result);
            }
        }
    }

    private RouteSnapshot awaitLeader(String shortCode, CompletableFuture<RouteSnapshot> existing) {
        try {
            return existing.get();
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while waiting for in-flight route load for shortCode: " + shortCode,
                    interruptedException
            );
        } catch (ExecutionException executionException) {
            throw rethrowUnchecked(shortCode, executionException.getCause());
        }
    }

    private static RuntimeException rethrowUnchecked(String shortCode, Throwable cause) {
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(
                "In-flight route load failed for shortCode: " + shortCode,
                cause
        );
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of route singleflight requests grouped by execution role")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
