package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Redis BitMap 布隆过滤器配置（用于 L1 未命中后前置拦截不存在短码，防止缓存穿透打穿 L2/分布式锁/MySQL）。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.bloom")
public record BloomFilterProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("cl:bloom:route") @NotBlank String key,
        @DefaultValue("1000000") @Positive long expectedInsertions,
        @DefaultValue("0.01") @DecimalMin(value = "0.0", inclusive = false) @DecimalMax(value = "1.0", inclusive = false) double fpp,
        @DefaultValue("true") boolean warmupOnStartup,
        @DefaultValue("1000") @Positive int warmupBatchSize,
        @DefaultValue("30000") @Positive long recoveryIntervalMs
) {
    public BloomFilterProperties(boolean enabled, String key, long expectedInsertions, double fpp,
                                 boolean warmupOnStartup, int warmupBatchSize) {
        this(enabled, key, expectedInsertions, fpp, warmupOnStartup, warmupBatchSize, 30_000L);
    }

    @ConstructorBinding
    public BloomFilterProperties {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (expectedInsertions <= 0) {
            throw new IllegalArgumentException("expectedInsertions must be greater than 0");
        }
        if (!Double.isFinite(fpp) || fpp <= 0.0 || fpp >= 1.0) {
            throw new IllegalArgumentException("fpp must be between 0 and 1 (exclusive)");
        }
        if (warmupBatchSize <= 0) {
            throw new IllegalArgumentException("warmupBatchSize must be greater than 0");
        }
        if (recoveryIntervalMs <= 0) {
            throw new IllegalArgumentException("recoveryIntervalMs must be greater than 0");
        }
    }
}
