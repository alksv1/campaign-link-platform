package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * L1 Caffeine JVM 本地路由缓存配置。
 * <p>
 * 1. 必须配置有界容量 {@code maxSize}：JVM 堆内存有限，无界本地缓存在短码规模增长或遭遇随机穿透流量时会持续膨胀并引发 OOM；
 * 2. {@code ttlSeconds}（默认 30s）必须远短于 L2 Redis TTL（默认 300s）：多实例部署下写后主动失效只能立刻清理本机 L1，
 *    其余实例需要依靠较短的本地 TTL 收敛短暂旧值窗口，在极低读延迟与多副本最终一致性之间取得平衡。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.l1")
public record L1RouteCacheProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("10000") @Positive long maxSize,
        @DefaultValue("30") @Positive long ttlSeconds
) {
    public L1RouteCacheProperties {
        if (maxSize <= 0) {
            throw new IllegalArgumentException("maxSize must be greater than 0");
        }
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds must be greater than 0");
        }
    }
}
