package com.alksv1.campaignlink.shortlink.redirect.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisCircuitBreakerTest {

    @Test
    void transitionsClosedToOpenToHalfOpenToClosedAndReopensOnProbeFailure() {
        MutableClock clock = new MutableClock(Instant.parse("2026-06-15T10:00:00Z"));
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RedisCircuitBreaker breaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 2),
                registry,
                clock
        );

        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.isEnabled()).isTrue();

        // 2 consecutive failures -> OPEN
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onFailure(new RuntimeException("timeout"));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();

        // Short-circuited during cooldown
        assertThat(breaker.tryAcquirePermission()).isFalse();
        assertThat(registry.get(RedisCircuitBreaker.CALLS_METRIC)
                .tag("name", RedisCircuitBreaker.BREAKER_NAME)
                .tag("outcome", "short_circuited").counter().count()).isEqualTo(1.0);

        // Advance past openDuration -> HALF_OPEN probe fails -> reopens immediately
        clock.advance(Duration.ofSeconds(11));
        assertThat(breaker.isOpen()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.HALF_OPEN);
        breaker.onFailure(new RuntimeException("still down"));
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.OPEN);
        assertThat(breaker.isOpen()).isTrue();

        // Advance again -> 2 probes succeed -> CLOSED
        clock.advance(Duration.ofSeconds(11));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onSuccess();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
    }

    @Test
    void bypassesWhenDisabledAndValidatesProperties() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RedisCircuitBreaker disabled = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(false, 2, Duration.ofSeconds(5), 1),
                registry,
                Clock.systemUTC()
        );
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.isOpen()).isFalse();
        assertThat(disabled.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);
        assertThat(disabled.tryAcquirePermission()).isTrue();
        disabled.onFailure();
        disabled.onSuccess();
        assertThat(disabled.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 0, Duration.ofSeconds(1), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 1, Duration.ofMillis(50), 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RedisCircuitBreakerProperties(true, 1, Duration.ofSeconds(1), 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
