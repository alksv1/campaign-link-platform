package com.alksv1.campaignlink.shortlink.redirect.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "short-link.cache.singleflight")
public record SingleflightProperties(
        @DefaultValue("true") boolean enabled
) {
}
