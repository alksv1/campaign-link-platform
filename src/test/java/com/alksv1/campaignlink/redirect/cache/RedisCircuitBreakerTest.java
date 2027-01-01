package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.RedirectServiceTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisCircuitBreakerTest {

    private SimpleMeterRegistry meterRegistry;
    private RedirectServiceTestSupport.MutableClock clock;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        clock = RedirectServiceTestSupport.mutableClock(Instant.parse("2026-06-15T04:00:00Z"));
    }

    @Test
    void transitionsThroughClosedOpenHalfOpenClosedWithDeterministicClock() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 3, Duration.ofSeconds(10), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, clock);

        assertThat(breaker.isEnabled()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(stateGauge()).isEqualTo(0.0);

        // 2 failures + 1 success keeps circuit CLOSED
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        // 3 consecutive failures trip CLOSED -> OPEN
        for (int i = 0; i < 3; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.onFailure();
        }
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(stateGauge()).isEqualTo(2.0);
        assertThat(transitionCount("closed", "open")).isEqualTo(1.0);

        // During open window, calls short-circuit
        clock.advance(Duration.ofSeconds(9));
        assertThat(breaker.isOpen()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(callCount("short_circuited")).isEqualTo(1.0);

        // After openDuration elapses (> waitDurationInOpenState), isOpen() turns false without transitioning until probe arrives
        clock.advance(Duration.ofSeconds(1).plusMillis(1));
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // Bounded HALF_OPEN probes (2 permitted, 3rd short-circuited)
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(stateGauge()).isEqualTo(1.0);
        assertThat(transitionCount("open", "half_open")).isEqualTo(1.0);

        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(callCount("probe_permitted")).isEqualTo(2.0);
        assertThat(callCount("short_circuited")).isEqualTo(2.0);

        // Both probes succeed -> HALF_OPEN -> CLOSED
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(stateGauge()).isEqualTo(0.0);
        assertThat(transitionCount("half_open", "closed")).isEqualTo(1.0);
    }

    @Test
    void reopensWhenHalfOpenProbesFail() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, clock);

        breaker.tryAcquirePermission();
        breaker.onFailure();
        breaker.tryAcquirePermission();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        clock.advance(Duration.ofSeconds(5).plusMillis(1));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        breaker.onFailure(new RuntimeException("redis still down"));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);

        clock.advance(Duration.ofSeconds(4));
        assertThat(breaker.tryAcquirePermission()).isFalse();

        clock.advance(Duration.ofSeconds(1).plusMillis(1));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        assertThat(transitionCount("open", "half_open")).isEqualTo(2.0);
    }

    @Test
    void reopensImmediatelyWhenAnyProbeFailsWithMultipleHalfOpenProbes() {
        RedisCircuitBreakerProperties props = new RedisCircuitBreakerProperties(
                true, 2, Duration.ofSeconds(5), 2
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(props, meterRegistry, clock);

        // Trip CLOSED -> OPEN
        breaker.tryAcquirePermission();
        breaker.onFailure();
        breaker.tryAcquirePermission();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);

        // Case 1: probe 1 fails, probe 2 succeeds -> must reopen immediately on probe 1 and stay OPEN
        clock.advance(Duration.ofSeconds(5).plusMillis(1));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        breaker.onFailure(new RuntimeException("probe 1 failed"));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(transitionCount("half_open", "open")).isEqualTo(1.0);
        assertThat(transitionCount("half_open", "closed")).isZero();

        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(transitionCount("half_open", "closed")).isZero();

        // Case 2: probe 1 succeeds, probe 2 fails -> must reopen instead of closing
        clock.advance(Duration.ofSeconds(5).plusMillis(1));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);

        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        breaker.onFailure(new RuntimeException("probe 2 failed"));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();
        assertThat(transitionCount("half_open", "open")).isEqualTo(2.0);
        assertThat(transitionCount("half_open", "closed")).isZero();
    }

    @Test
    void bypassesCircuitBreakerCompletelyWhenDisabled() {
        RedisCircuitBreakerProperties disabledProps = new RedisCircuitBreakerProperties(
                false, 1, Duration.ofSeconds(10), 1
        );
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(disabledProps, meterRegistry, clock);

        assertThat(breaker.isEnabled()).isFalse();
        for (int i = 0; i < 5; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.onFailure();
        }
        breaker.onSuccess();

        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(callCount("bypass")).isEqualTo(5.0);
        assertThat(transitionCount("closed", "open")).isZero();
    }

    @Test
    void rejectsInvalidCircuitBreakerProperties() {
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 0, Duration.ofSeconds(10), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, null, 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofMillis(99), 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private double stateGauge() {
        return meterRegistry.get(RedisCircuitBreaker.STATE_METRIC).gauge().value();
    }

    private double callCount(String outcome) {
        return meterRegistry.get(RedisCircuitBreaker.CALLS_METRIC)
                .tag(RedisCircuitBreaker.OUTCOME_TAG, outcome)
                .counter()
                .count();
    }

    private double transitionCount(String from, String to) {
        return meterRegistry.get(RedisCircuitBreaker.TRANSITIONS_METRIC)
                .tag(RedisCircuitBreaker.FROM_TAG, from)
                .tag(RedisCircuitBreaker.TO_TAG, to)
                .counter()
                .count();
    }
}
