package com.alksv1.campaignlink.shortlink.sync;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "short-link.policy-sync.rocketmq")
public record PolicySyncRocketMqProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("127.0.0.1:9876") String namesrvAddr,
        @DefaultValue("short-link-policy-sync") @NotBlank String topic,
        @DefaultValue("*") @NotBlank String tag,
        @DefaultValue("short-link-policy-sync-consumer") @NotBlank String consumerGroup,
        @DefaultValue("2") @Min(1) int consumeThreadMin,
        @DefaultValue("4") @Min(1) int consumeThreadMax,
        @DefaultValue("16") @Min(1) int consumeBatchMaxSize,
        @DefaultValue("5") @Min(0) int maxReconsumeTimes,
        @DefaultValue("false") boolean vipChannelEnabled
) {
    public PolicySyncRocketMqProperties {
        namesrvAddr = namesrvAddr == null ? null : namesrvAddr.trim();
        if (enabled && (namesrvAddr == null || namesrvAddr.isBlank())) {
            throw new IllegalArgumentException("namesrvAddr must not be blank when policy sync RocketMQ is enabled");
        }
        topic = requireNonBlank(topic, "topic");
        tag = requireNonBlank(tag, "tag");
        consumerGroup = requireNonBlank(consumerGroup, "consumerGroup");
        if (consumeThreadMin < 1) {
            throw new IllegalArgumentException("consumeThreadMin must be greater than or equal to 1");
        }
        if (consumeThreadMax < consumeThreadMin) {
            throw new IllegalArgumentException("consumeThreadMax must be greater than or equal to consumeThreadMin");
        }
        if (consumeBatchMaxSize < 1) {
            throw new IllegalArgumentException("consumeBatchMaxSize must be greater than or equal to 1");
        }
        if (maxReconsumeTimes < 0) {
            throw new IllegalArgumentException("maxReconsumeTimes must be greater than or equal to 0");
        }
    }

    public static PolicySyncRocketMqProperties enabledDefaults() {
        return new PolicySyncRocketMqProperties(
                true,
                "127.0.0.1:9876",
                "short-link-policy-sync",
                "*",
                "short-link-policy-sync-consumer",
                2,
                4,
                16,
                5,
                false
        );
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        return value.trim();
    }
}
