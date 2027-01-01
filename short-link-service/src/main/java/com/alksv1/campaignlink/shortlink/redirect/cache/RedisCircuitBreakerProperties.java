package com.alksv1.campaignlink.shortlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "short-link.cache.redis-circuit-breaker")
public record RedisCircuitBreakerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5") @Min(1) int failureThreshold,
        @DefaultValue("10s") @NotNull @DurationMin(millis = 100) Duration openDuration,
        @DefaultValue("2") @Min(1) int halfOpenMaxProbes
) {
    public static final Duration MIN_OPEN_DURATION = Duration.ofMillis(100);

    public RedisCircuitBreakerProperties {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be greater than or equal to 1");
        }
        if (openDuration == null || openDuration.compareTo(MIN_OPEN_DURATION) < 0) {
            throw new IllegalArgumentException("openDuration must be at least 100ms");
        }
        if (halfOpenMaxProbes < 1) {
            throw new IllegalArgumentException("halfOpenMaxProbes must be greater than or equal to 1");
        }
    }
}
