package com.alksv1.campaignlink.shortlink.click;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationPropertiesBinding;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;

import java.util.Locale;

@Configuration
@EnableConfigurationProperties({
        ClickEventsProperties.class,
        ClickEventsDegradationProperties.class,
        ClickEventsRocketMqProperties.class
})
public class ClickEventsConfig {

    @Bean
    @ConditionalOnProperty(prefix = "short-link.click-events", name = "mode", havingValue = "rocketmq")
    @ConditionalOnMissingBean(RocketMqProducerClient.class)
    public RocketMqProducerClient rocketMqProducerClient(ClickEventsRocketMqProperties properties) {
        return new DefaultRocketMqProducerClient(properties);
    }

    @Bean
    @ConfigurationPropertiesBinding
    public Converter<String, ClickEventsDegradationLevel> clickEventsDegradationLevelConverter() {
        return new StringToClickEventsDegradationLevelConverter();
    }

    public static final class StringToClickEventsDegradationLevelConverter
            implements Converter<String, ClickEventsDegradationLevel> {

        @Override
        public ClickEventsDegradationLevel convert(String source) {
            if (source == null || source.isBlank()) {
                return null;
            }
            String normalized = source.trim().replace('-', '_').toUpperCase(Locale.ROOT);
            return ClickEventsDegradationLevel.valueOf(normalized);
        }
    }
}
