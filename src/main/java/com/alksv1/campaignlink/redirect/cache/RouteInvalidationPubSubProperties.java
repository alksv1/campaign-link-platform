package com.alksv1.campaignlink.redirect.cache;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * 跨实例 L1 路由缓存失效广播（Redis Pub/Sub）配置。
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.cache.invalidation-pubsub")
public record RouteInvalidationPubSubProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("cl:route:invalidate") @NotBlank String channel
) {
    public RouteInvalidationPubSubProperties {
        if (channel == null || channel.isBlank()) {
            throw new IllegalArgumentException("channel must not be blank");
        }
    }
}
