package com.alksv1.campaignlink.shortlink.redirect.cache;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "short-link.cache.l2")
public record L2RouteCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("sl:route:") @NotBlank String keyPrefix,
        @DefaultValue("300") @Positive long ttlSeconds,
        @DefaultValue("60") @PositiveOrZero long jitterSeconds
) {
    public L2RouteCacheProperties {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            throw new IllegalArgumentException("keyPrefix must not be blank");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be greater than 0");
        }
        if (jitterSeconds < 0) {
            throw new IllegalArgumentException("jitterSeconds must be greater than or equal to 0");
        }
    }
}
