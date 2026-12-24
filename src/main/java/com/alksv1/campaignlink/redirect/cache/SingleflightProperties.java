package com.alksv1.campaignlink.redirect.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 单机 Singleflight 请求合并配置。
 * <p>
 * 开启后，同一 JVM 内对相同 {@code shortCode} 的并发 L1 MISS 回源请求会被合并为单次回源，
 * 其余跟随线程复用领跑者的回源结果或异常，防止热点短码失效或冷启动瞬间打爆 Redis 与 MySQL。
 */
@ConfigurationProperties(prefix = "campaign-link.cache.singleflight")
public record SingleflightProperties(
        @DefaultValue("true") boolean enabled
) {
}
