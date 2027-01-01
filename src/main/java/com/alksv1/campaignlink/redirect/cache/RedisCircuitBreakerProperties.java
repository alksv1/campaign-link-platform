package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * 跳转链路基于 Resilience4j 的 Redis 熔断器配置（保护布隆过滤器、L2 Redis 路由缓存与失效广播）。
 * <p>
 * 配合 Lettuce 短命令超时（如 {@code 100ms}）使用：当 Redis 持续超时或不可达达到连续失败阈值时，
 * 熔断器快速打开并在冷却窗口内短路所有 Redis 访问（统一 fail-open 降级至下游链路），
 * 避免每个请求都重复阻塞在命令超时上拖垮 Tomcat 线程池。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.redis-circuit-breaker")
public record RedisCircuitBreakerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5") @Min(1) int failureThreshold,
        @DefaultValue("10s") @NotNull @DurationMin(millis = 100) Duration openDuration,
        @DefaultValue("2") @Min(1) int halfOpenMaxProbes
) {
    public static final Duration MIN_OPEN_DURATION = Duration.ofMillis(100);

    public RedisCircuitBreakerProperties {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be greater than or equal to 1");
        }
        if (openDuration == null || openDuration.compareTo(MIN_OPEN_DURATION) < 0) {
            throw new IllegalArgumentException("openDuration must be at least 100ms");
        }
        if (halfOpenMaxProbes < 1) {
            throw new IllegalArgumentException("halfOpenMaxProbes must be greater than or equal to 1");
        }
    }
}
