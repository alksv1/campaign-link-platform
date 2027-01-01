package com.alksv1.campaignlink.shortlink.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(PolicySyncRocketMqProperties.class)
public class PolicySyncConfig {

    @Bean
    @ConditionalOnProperty(prefix = "short-link.policy-sync.rocketmq", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(RocketMqConsumerClient.class)
    public RocketMqConsumerClient rocketMqConsumerClient(PolicySyncRocketMqProperties properties) {
        return new DefaultRocketMqConsumerClient(properties);
    }
}
