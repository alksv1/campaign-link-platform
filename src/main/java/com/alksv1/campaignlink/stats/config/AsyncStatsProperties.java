package com.alksv1.campaignlink.stats.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * 异步点击聚合与批量落库配置（解耦 302 跳转热路径与同步 MySQL 明细写入）。
 *
 * <p>通过有界阻塞队列 + 单后台聚合刷新线程将每秒高频点击按分钟与低基数维度预聚合为批次写入
 * {@code click_stats_minute}；关闭 {@code enabled=false} 时自动回退至同步明细写入
 * {@code DatabaseClickEventRecorder}，便于压测 A/B 对比与灰度回滚。</p>
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.stats.async")
public record AsyncStatsProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("65536") @Min(1) int queueCapacity,
        @DefaultValue("1000ms") @NotNull @DurationMin(millis = 50) Duration flushInterval,
        @DefaultValue("10000") @Min(1) int maxBatchEvents,
        @DefaultValue("500") @Min(1) int maxBatchBuckets,
        @DefaultValue("5s") @NotNull @DurationMin(millis = 100) Duration shutdownTimeout
) {
    public static final Duration MIN_FLUSH_INTERVAL = Duration.ofMillis(50);
    public static final Duration MIN_SHUTDOWN_TIMEOUT = Duration.ofMillis(100);

    public AsyncStatsProperties {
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
}
