package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * L1 Caffeine JVM 本地路由缓存配置（含逻辑过期与陈旧路由兜底参数）。
 * <p>
 * 1. 必须配置有界容量 {@code maxSize}：JVM 堆内存有限，无界本地缓存在短码规模增长或遭遇随机穿透流量时会持续膨胀并引发 OOM；
 * 2. {@code ttlSeconds}（默认 30s）作为逻辑过期阈值（关闭逻辑过期时等价于物理 TTL），远短于 L2 Redis TTL（默认 300s），
 *    在低延迟与多副本最终一致性之间取得平衡；
 * 3. 开启 {@code logicalExpireEnabled} 后，Caffeine 物理过期时间为 {@code ttlSeconds + staleTtlSeconds}（默认 330s）：
 *    在逻辑过期后、物理过期前的陈旧窗口内，读请求直接零阻塞返回现有快照，同时由有界后台线程池按 key 去重异步刷新 L1；
 *    并在写入时叠加 {@code [0, logicalTtlJitterSeconds]} 随机抖动打散批量过期波峰；
 * 4. 后台异步刷新线程池严格有界（{@code refreshThreads} 与 {@code refreshQueueCapacity}），避免高并发过期波峰创建无界线程或积压堆内存。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.l1")
public record L1RouteCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10000") @Positive long maxSize,
        @DefaultValue("30") @Positive long ttlSeconds,
        @DefaultValue("true") boolean logicalExpireEnabled,
        @DefaultValue("300") @Min(0) long staleTtlSeconds,
        @DefaultValue("5") @Min(0) long logicalTtlJitterSeconds,
        @DefaultValue("4") @Min(1) int refreshThreads,
        @DefaultValue("256") @Min(1) int refreshQueueCapacity
) {
    @ConstructorBinding
    public L1RouteCacheProperties {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be greater than 0");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be greater than 0");
        }
        if (staleTtlSeconds < 0) {
            throw new IllegalArgumentException("staleTtlSeconds must be greater than or equal to 0");
        }
        if (logicalTtlJitterSeconds < 0) {
            throw new IllegalArgumentException("logicalTtlJitterSeconds must be greater than or equal to 0");
        }
        if (refreshThreads < 1) {
            throw new IllegalArgumentException("refreshThreads must be greater than or equal to 1");
        }
        if (refreshQueueCapacity < 1) {
            throw new IllegalArgumentException("refreshQueueCapacity must be greater than or equal to 1");
        }
    }

    public L1RouteCacheProperties(boolean enabled, long maxSize, long ttlSeconds) {
        this(enabled, maxSize, ttlSeconds, true, 300L, 5L, 4, 256);
    }

    /**
     * 计算 Caffeine 实际使用的物理写入过期时长（秒）：
     * 开启逻辑过期时为 {@code ttlSeconds + staleTtlSeconds}，关闭时退化为纯物理 {@code ttlSeconds}。
     */
    public long physicalTtlSeconds() {
        return logicalExpireEnabled ? Math.addExact(ttlSeconds, staleTtlSeconds) : ttlSeconds;
    }
}
