package com.alksv1.campaignlink.shortlink.click;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "short-link.click-events")
public record ClickEventsProperties(
        @DefaultValue("disabled") @NotNull Mode mode,
        @DefaultValue("65536") @Min(1) int queueCapacity,
        @DefaultValue("1000ms") @NotNull @DurationMin(millis = 50) Duration flushInterval,
        @DefaultValue("10000") @Min(1) int maxBatchEvents,
        @DefaultValue("500") @Min(1) int maxBatchBuckets,
        @DefaultValue("5s") @NotNull @DurationMin(millis = 100) Duration shutdownTimeout
) {
    public static final Duration MIN_FLUSH_INTERVAL = Duration.ofMillis(50);
    public static final Duration MIN_SHUTDOWN_TIMEOUT = Duration.ofMillis(100);

    public ClickEventsProperties {
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("queueCapacity must be greater than or equal to 1");
        }
        if (flushInterval == null || flushInterval.compareTo(MIN_FLUSH_INTERVAL) < 0) {
            throw new IllegalArgumentException("flushInterval must be at least 50ms");
        }
        if (maxBatchEvents < 1) {
            throw new IllegalArgumentException("maxBatchEvents must be greater than or equal to 1");
        }
        if (maxBatchBuckets < 1) {
            throw new IllegalArgumentException("maxBatchBuckets must be greater than or equal to 1");
        }
        if (shutdownTimeout == null || shutdownTimeout.compareTo(MIN_SHUTDOWN_TIMEOUT) < 0) {
            throw new IllegalArgumentException("shutdownTimeout must be at least 100ms");
        }
    }

    public enum Mode {
        DISABLED,
        ROCKETMQ
    }
}
