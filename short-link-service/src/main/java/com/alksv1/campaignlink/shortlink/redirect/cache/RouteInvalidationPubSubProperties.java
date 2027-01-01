package com.alksv1.campaignlink.shortlink.redirect.cache;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "short-link.cache.invalidation-pubsub")
public record RouteInvalidationPubSubProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("sl:route:invalidate") @NotBlank String channel
) {
    public RouteInvalidationPubSubProperties {
        if (channel == null || channel.isBlank()) {
            throw new IllegalArgumentException("channel must not be blank");
        }
    }
}
