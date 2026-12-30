package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * 跳转链路 MySQL 路由回源并发限流配置（基于零依赖 {@link java.util.concurrent.Semaphore}）。
 * <p>
 * 专门保护冷未命中、缓存冷启动或 Redis 熔断打开时的 MySQL 路由查询并发上限，
 * 避免无界回源风暴打满 HikariCP 连接池与数据库 CPU；超过并发上限且在 {@code acquireTimeout} 内
 * 无法拿到许可时快速降级返回 HTTP 503，并附带 {@code Retry-After} 与 {@code Cache-Control: no-store} 响应头。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.db-backsource-limiter")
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
