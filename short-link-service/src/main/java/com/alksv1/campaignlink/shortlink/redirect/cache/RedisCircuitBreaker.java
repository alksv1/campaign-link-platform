package com.alksv1.campaignlink.shortlink.redirect.cache;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.IllegalStateTransitionException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Component
public class RedisCircuitBreaker {

    public static final String BREAKER_NAME = "redis-route";
    public static final String STATE_METRIC = "resilience4j.circuitbreaker.state";
    public static final String CALLS_METRIC = "resilience4j.circuitbreaker.calls";
    public static final String TRANSITIONS_METRIC = "resilience4j.circuitbreaker.transitions";
    public static final String NAME_TAG = "name";
    public static final String OUTCOME_TAG = "outcome";
    public static final String FROM_TAG = "from";
    public static final String TO_TAG = "to";

    private static final Logger log = LoggerFactory.getLogger(RedisCircuitBreaker.class);
    private static final RuntimeException DEFAULT_FAILURE = new IllegalStateException("Redis call failed");

    private final RedisCircuitBreakerProperties properties;
    private final Clock clock;
    private final CircuitBreaker delegate;
    private final Object stateLock = new Object();
    private volatile Instant openUntil;

    private final Counter callsPermittedCounter;
    private final Counter callsProbePermittedCounter;
    private final Counter callsShortCircuitedCounter;
    private final Counter callsBypassCounter;

    private final Counter closedToOpenCounter;
    private final Counter openToHalfOpenCounter;
    private final Counter halfOpenToClosedCounter;
    private final Counter halfOpenToOpenCounter;

    public RedisCircuitBreaker(
            RedisCircuitBreakerProperties properties,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.failureThreshold())
                .minimumNumberOfCalls(properties.failureThreshold())
                .failureRateThreshold(100.0f)
                .waitDurationInOpenState(properties.openDuration())
                .permittedNumberOfCallsInHalfOpenState(properties.halfOpenMaxProbes())
                .clock(clock)
                .build();
        this.delegate = CircuitBreaker.of(BREAKER_NAME, config);

        Gauge.builder(STATE_METRIC, this, breaker -> breaker.state().metricValue())
                .description("Current state of the Redis circuit breaker (0=CLOSED, 1=HALF_OPEN, 2=OPEN)")
                .tag(NAME_TAG, BREAKER_NAME)
                .register(meterRegistry);

        this.callsPermittedCounter = registerCallsCounter(meterRegistry, "permitted");
        this.callsProbePermittedCounter = registerCallsCounter(meterRegistry, "probe_permitted");
        this.callsShortCircuitedCounter = registerCallsCounter(meterRegistry, "short_circuited");
        this.callsBypassCounter = registerCallsCounter(meterRegistry, "bypass");

        this.closedToOpenCounter = registerTransitionCounter(meterRegistry, "closed", "open");
        this.openToHalfOpenCounter = registerTransitionCounter(meterRegistry, "open", "half_open");
        this.halfOpenToClosedCounter = registerTransitionCounter(meterRegistry, "half_open", "closed");
        this.halfOpenToOpenCounter = registerTransitionCounter(meterRegistry, "half_open", "open");

        this.delegate.getEventPublisher().onStateTransition(event -> {
            CircuitBreaker.StateTransition transition = event.getStateTransition();
            if (transition.getToState() == CircuitBreaker.State.OPEN) {
                this.openUntil = this.clock.instant().plus(properties.openDuration());
            } else {
                this.openUntil = null;
            }
            recordTransition(transition);
        });
    }

    public boolean tryAcquirePermission() {
        if (!properties.enabled()) {
            callsBypassCounter.increment();
            return true;
        }
        CircuitBreaker.State before = delegate.getState();
        boolean permitted = delegate.tryAcquirePermission();
        if (!permitted) {
            callsShortCircuitedCounter.increment();
            return false;
        }
        if (before == CircuitBreaker.State.OPEN || before == CircuitBreaker.State.HALF_OPEN) {
            callsProbePermittedCounter.increment();
        } else {
            callsPermittedCounter.increment();
        }
        return true;
    }

    public void onSuccess() {
        if (!properties.enabled()) {
            return;
        }
        synchronized (stateLock) {
            delegate.onSuccess(0L, TimeUnit.NANOSECONDS);
        }
    }

    public void onFailure() {
        onFailure(DEFAULT_FAILURE);
    }

    public void onFailure(Throwable throwable) {
        if (!properties.enabled()) {
            return;
        }
        Throwable cause = throwable != null ? throwable : DEFAULT_FAILURE;
        synchronized (stateLock) {
            if (delegate.getState() == CircuitBreaker.State.HALF_OPEN) {
                try {
                    delegate.transitionToOpenState();
                } catch (IllegalStateTransitionException ignored) {
                    // Concurrent probe already transitioned out of HALF_OPEN
                }
                return;
            }
            delegate.onError(0L, TimeUnit.NANOSECONDS, cause);
        }
    }

    public State state() {
        if (!properties.enabled()) {
            return State.CLOSED;
        }
        return switch (delegate.getState()) {
            case OPEN, FORCED_OPEN -> State.OPEN;
            case HALF_OPEN -> State.HALF_OPEN;
            default -> State.CLOSED;
        };
    }

    public boolean isOpen() {
        if (!properties.enabled()) {
            return false;
        }
        CircuitBreaker.State current = delegate.getState();
        if (current == CircuitBreaker.State.FORCED_OPEN) {
            return true;
        }
        if (current != CircuitBreaker.State.OPEN) {
            return false;
        }
        Instant deadline = this.openUntil;
        return deadline == null || !clock.instant().isAfter(deadline);
    }

    public boolean isEnabled() {
        return properties.enabled();
    }

    private void recordTransition(CircuitBreaker.StateTransition transition) {
        switch (transition) {
            case CLOSED_TO_OPEN -> {
                closedToOpenCounter.increment();
                log.warn(
                        "Redis circuit breaker opened; short-circuiting Redis calls during cooldown: failureThreshold={}, openDurationMs={}",
                        properties.failureThreshold(),
                        properties.openDuration().toMillis()
                );
            }
            case OPEN_TO_HALF_OPEN -> {
                openToHalfOpenCounter.increment();
                log.info(
                        "Redis circuit breaker entered HALF_OPEN state: halfOpenMaxProbes={}",
                        properties.halfOpenMaxProbes()
                );
            }
            case HALF_OPEN_TO_CLOSED -> {
                halfOpenToClosedCounter.increment();
                log.info("Redis circuit breaker half-open probes succeeded; recovered to CLOSED");
            }
            case HALF_OPEN_TO_OPEN -> {
                halfOpenToOpenCounter.increment();
                log.warn(
                        "Redis circuit breaker half-open probe failed; reopened: openDurationMs={}",
                        properties.openDuration().toMillis()
                );
            }
            default -> {
                // Ignore non-standard transitions
            }
        }
    }

    private static Counter registerCallsCounter(MeterRegistry meterRegistry, String outcome) {
        return Counter.builder(CALLS_METRIC)
                .description("Number of Redis circuit breaker permission checks grouped by outcome")
                .tag(NAME_TAG, BREAKER_NAME)
                .tag(OUTCOME_TAG, outcome)
                .register(meterRegistry);
    }

    private static Counter registerTransitionCounter(MeterRegistry meterRegistry, String from, String to) {
        return Counter.builder(TRANSITIONS_METRIC)
                .description("Number of Redis circuit breaker state transitions")
                .tag(NAME_TAG, BREAKER_NAME)
                .tag(FROM_TAG, from)
                .tag(TO_TAG, to)
                .register(meterRegistry);
    }

    public enum State {
        CLOSED(0),
        HALF_OPEN(1),
        OPEN(2);

        private final int metricValue;

        State(int metricValue) {
            this.metricValue = metricValue;
        }

        public int metricValue() {
            return metricValue;
        }
    }
}
