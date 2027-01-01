package com.alksv1.campaignlink.campaign.stats;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "campaign.stats.rocketmq")
public record ClickStatsRocketMqProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("127.0.0.1:9876") String namesrvAddr,
        @DefaultValue("short-link-click-stats") String topic,
        @DefaultValue("MARKETING") String tag,
        @DefaultValue("campaign-click-stats-consumer") String consumerGroup,
        @DefaultValue("2") int consumeThreadMin,
        @DefaultValue("4") int consumeThreadMax,
        @DefaultValue("16") int consumeBatchMaxSize,
        @DefaultValue("5") int maxReconsumeTimes,
        @DefaultValue("false") boolean vipChannelEnabled
) {
    public ClickStatsRocketMqProperties {
        namesrvAddr = namesrvAddr == null ? null : namesrvAddr.trim();
        if (enabled && (namesrvAddr == null || namesrvAddr.isBlank())) {
            throw new IllegalArgumentException("namesrvAddr must not be blank when stats RocketMQ is enabled");
        }
        topic = requireNonBlank(topic, "topic");
        tag = requireNonBlank(tag, "tag");
        consumerGroup = requireNonBlank(consumerGroup, "consumerGroup");
        if (consumeThreadMin < 1) {
            throw new IllegalArgumentException("consumeThreadMin must be >= 1");
        }
        if (consumeThreadMax < consumeThreadMin) {
            throw new IllegalArgumentException("consumeThreadMax must be >= consumeThreadMin");
        }
        if (consumeBatchMaxSize < 1) {
            throw new IllegalArgumentException("consumeBatchMaxSize must be >= 1");
        }
        if (maxReconsumeTimes < 0) {
            throw new IllegalArgumentException("maxReconsumeTimes must be >= 0");
        }
    }

    public static ClickStatsRocketMqProperties enabledDefaults() {
        return new ClickStatsRocketMqProperties(true, "127.0.0.1:9876", "short-link-click-stats",
                "MARKETING", "campaign-click-stats-consumer", 2, 4, 16, 5, false);
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
