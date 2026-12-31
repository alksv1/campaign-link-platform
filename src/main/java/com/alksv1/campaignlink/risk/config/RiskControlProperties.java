package com.alksv1.campaignlink.risk.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "campaign-link.risk")
public record RiskControlProperties(
        @DefaultValue("true") boolean banSyncOnStartup,
        @DefaultValue(DEFAULT_REDIS_KEY_PREFIX) String redisKeyPrefix,
        @DefaultValue Ban ban
) {
    public static final String DEFAULT_REDIS_KEY_PREFIX = "cl:ban:campaign:";
    public static final long DEFAULT_LOCAL_RECHECK_INTERVAL_MS = 5_000L;
    public static final long DEFAULT_SHORT_CODE_INDEX_MAX_SIZE = 100_000L;

    @ConstructorBinding
    public RiskControlProperties {
        if (redisKeyPrefix == null || redisKeyPrefix.isBlank()) {
            redisKeyPrefix = DEFAULT_REDIS_KEY_PREFIX;
        }
        if (ban == null) {
            ban = Ban.defaults();
        }
    }

    public RiskControlProperties(boolean banSyncOnStartup, String redisKeyPrefix) {
        this(banSyncOnStartup, redisKeyPrefix, Ban.defaults());
    }

    public long localRecheckIntervalMs() {
        return ban.localRecheckIntervalMs();
    }

    public long shortCodeIndexMaxSize() {
        return ban.shortCodeIndexMaxSize();
    }

    public static RiskControlProperties defaults() {
        return new RiskControlProperties(true, DEFAULT_REDIS_KEY_PREFIX, Ban.defaults());
    }

    public record Ban(
            @DefaultValue("5000") long localRecheckIntervalMs,
            @DefaultValue("100000") long shortCodeIndexMaxSize
    ) {
        @ConstructorBinding
        public Ban {
            if (localRecheckIntervalMs < 0L) {
                throw new IllegalArgumentException("localRecheckIntervalMs must not be negative");
            }
            if (shortCodeIndexMaxSize <= 0L) {
                throw new IllegalArgumentException("shortCodeIndexMaxSize must be positive");
            }
        }

        public Ban(long localRecheckIntervalMs) {
            this(localRecheckIntervalMs, DEFAULT_SHORT_CODE_INDEX_MAX_SIZE);
        }

        public static Ban defaults() {
            return new Ban(DEFAULT_LOCAL_RECHECK_INTERVAL_MS, DEFAULT_SHORT_CODE_INDEX_MAX_SIZE);
        }
    }
}
