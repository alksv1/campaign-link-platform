package com.alksv1.campaignlink.shortlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "short-link.cache.l1")
public record L1RouteCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10000") @Positive long maxSize,
        @DefaultValue("30") @Positive long ttlSeconds,
        @DefaultValue("true") boolean logicalExpireEnabled,
        @DefaultValue("300") @Min(0) long staleTtlSeconds,
        @DefaultValue("5") @Min(0) long logicalTtlJitterSeconds,
        @DefaultValue("4") @Min(1) int refreshThreads,
        @DefaultValue("256") @Min(1) int refreshQueueCapacity
) {
    @ConstructorBinding
    public L1RouteCacheProperties {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be greater than 0");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be greater than 0");
        }
        if (staleTtlSeconds < 0) {
            throw new IllegalArgumentException("staleTtlSeconds must be greater than or equal to 0");
        }
        if (logicalTtlJitterSeconds < 0) {
            throw new IllegalArgumentException("logicalTtlJitterSeconds must be greater than or equal to 0");
        }
        if (refreshThreads < 1) {
            throw new IllegalArgumentException("refreshThreads must be greater than or equal to 1");
        }
        if (refreshQueueCapacity < 1) {
            throw new IllegalArgumentException("refreshQueueCapacity must be greater than or equal to 1");
        }
    }

    public L1RouteCacheProperties(boolean enabled, long maxSize, long ttlSeconds) {
        this(enabled, maxSize, ttlSeconds, true, 300L, 5L, 4, 256);
    }

    public long physicalTtlSeconds() {
        return logicalExpireEnabled ? Math.addExact(ttlSeconds, staleTtlSeconds) : ttlSeconds;
    }
}
