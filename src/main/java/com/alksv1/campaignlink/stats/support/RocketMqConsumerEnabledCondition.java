package com.alksv1.campaignlink.stats.support;

import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/**
 * 组合条件：仅当 RocketMQ 总开关开启且消费者开关开启（缺省为开启）时生效。
 */
public final class RocketMqConsumerEnabledCondition extends AllNestedConditions {

    public RocketMqConsumerEnabledCondition() {
        super(ConfigurationPhase.REGISTER_BEAN);
    }

    @ConditionalOnProperty(prefix = "campaign-link.stats.rocketmq", name = "enabled", havingValue = "true")
    static class RocketMqEnabled {
    }

    @ConditionalOnProperty(
            prefix = "campaign-link.stats.rocketmq",
            name = "consumer-enabled",
            havingValue = "true",
            matchIfMissing = true
    )
    static class ConsumerEnabled {
    }
}
