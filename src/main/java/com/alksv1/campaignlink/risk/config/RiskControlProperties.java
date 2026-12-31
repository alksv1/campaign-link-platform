package com.alksv1.campaignlink.risk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "campaign-link.risk")
public record RiskControlProperties(
        boolean banSyncOnStartup,
        String redisKeyPrefix
) {
    public static final String DEFAULT_REDIS_KEY_PREFIX = "cl:ban:campaign:";

    public RiskControlProperties {
        if (redisKeyPrefix == null || redisKeyPrefix.isBlank()) {
            redisKeyPrefix = DEFAULT_REDIS_KEY_PREFIX;
        }
    }

    public static RiskControlProperties defaults() {
        return new RiskControlProperties(true, DEFAULT_REDIS_KEY_PREFIX);
    }
}
