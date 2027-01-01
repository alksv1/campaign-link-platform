package com.alksv1.campaignlink.stats.config;

import com.alksv1.campaignlink.stats.model.StatsDegradationLevel;
import com.alksv1.campaignlink.stats.support.DefaultRocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.DefaultRocketMqProducerClient;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerEnabledCondition;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;

import java.util.Locale;

/**
 * 点击统计模块配置，注册异步点击聚合、二态过载保护与 RocketMQ 管道属性绑定。
 */
@Configuration
@EnableConfigurationProperties({
        AsyncStatsProperties.class,
        StatsDegradationProperties.class,
        StatsRocketMqProperties.class
})
public class StatsConfig {

    @Bean
    @ConditionalOnProperty(prefix = "campaign-link.stats.rocketmq", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(RocketMqProducerClient.class)
    public RocketMqProducerClient rocketMqProducerClient(StatsRocketMqProperties properties) {
        return new DefaultRocketMqProducerClient(properties);
    }

    @Bean
    @Conditional(RocketMqConsumerEnabledCondition.class)
    @ConditionalOnMissingBean(RocketMqConsumerClient.class)
    public RocketMqConsumerClient rocketMqConsumerClient(StatsRocketMqProperties properties) {
        return new DefaultRocketMqConsumerClient(properties);
    }

    /**
     * 允许空白环境变量（如 {@code STATS_DEGRADATION_FORCED_LEVEL="   "}）平滑绑定为 {@code null}（自动模式）。
     */
    @Bean
    @ConfigurationPropertiesBinding
    public Converter<String, StatsDegradationLevel> statsDegradationLevelConverter() {
        return new StringToStatsDegradationLevelConverter();
    }

    public static final class StringToStatsDegradationLevelConverter
            implements Converter<String, StatsDegradationLevel> {

        @Override
        public StatsDegradationLevel convert(String source) {
            if (source == null || source.isBlank()) {
                return null;
            }
            String normalized = source.trim().replace('-', '_').toUpperCase(Locale.ROOT);
            return StatsDegradationLevel.valueOf(normalized);
        }
    }
}
