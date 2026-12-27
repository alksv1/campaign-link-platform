package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * 跨实例原生 Redis 分布式锁配置（用于保护热点短码 L2 MISS 后的 MySQL 回源路径）。
 * <p>
 * 配合单机 Singleflight 使用：Singleflight 先合并同一 JVM 内的并发回源，
 * 分布式锁再将多实例间针对同一短码的并发回源串行化，仅允许持锁实例查库回填 L2。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.lock")
public record DistributedLockProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("cl:lock:route:") @NotBlank String keyPrefix,
        @DefaultValue("3000") @Positive long leaseMs,
        @DefaultValue("5") @PositiveOrZero int retryMaxAttempts,
        @DefaultValue("30") @Positive long retryWaitMs
) {
    public DistributedLockProperties {
        if (keyPrefix == null || keyPrefix.isBlank()) {
            throw new IllegalArgumentException("keyPrefix must not be blank");
        }
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("leaseMs must be greater than 0");
        }
        if (retryMaxAttempts < 0) {
            throw new IllegalArgumentException("retryMaxAttempts must be greater than or equal to 0");
        }
        if (retryWaitMs <= 0) {
            throw new IllegalArgumentException("retryWaitMs must be greater than 0");
        }
    }
}
