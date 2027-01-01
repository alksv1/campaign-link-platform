package com.alksv1.campaignlink.shortlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "short-link.cache.db-backsource-limiter")
public record DbBacksourceLimiterProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("20") @Min(1) int maxConcurrent,
        @DefaultValue("20ms") @NotNull @DurationMin(millis = 0) Duration acquireTimeout,
        @DefaultValue("1") @Min(1) int retryAfterSeconds
) {
    public DbBacksourceLimiterProperties {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be greater than or equal to 1");
        }
        if (acquireTimeout == null || acquireTimeout.isNegative()) {
            throw new IllegalArgumentException("acquireTimeout must be greater than or equal to 0ms");
        }
        if (retryAfterSeconds < 1) {
            throw new IllegalArgumentException("retryAfterSeconds must be greater than or equal to 1");
        }
    }
}
