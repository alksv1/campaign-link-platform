package com.alksv1.campaignlink.shortlink.click;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

@Validated
@ConfigurationProperties(prefix = "short-link.click-events.rocketmq")
public record ClickEventsRocketMqProperties(
        @DefaultValue("127.0.0.1:9876") @NotBlank String namesrvAddr,
        @DefaultValue("short-link-click-stats") @NotBlank String topic,
        @DefaultValue("short-link-click-events-producer") @NotBlank String producerGroup,
        @DefaultValue("1500ms") @NotNull Duration sendTimeout,
        @DefaultValue("0") @Min(0) @Max(5) int retryTimesWhenSendFailed,
        @DefaultValue("false") boolean vipChannelEnabled
) {
    public static final int MAX_RETRY_TIMES = 5;

    public ClickEventsRocketMqProperties {
        namesrvAddr = requireNonBlank(namesrvAddr, "namesrvAddr");
        topic = requireNonBlank(topic, "topic");
        producerGroup = requireNonBlank(producerGroup, "producerGroup");
        if (sendTimeout == null || sendTimeout.isZero() || sendTimeout.isNegative()) {
            throw new IllegalArgumentException("sendTimeout must be a positive duration");
        }
        if (retryTimesWhenSendFailed < 0 || retryTimesWhenSendFailed > MAX_RETRY_TIMES) {
            throw new IllegalArgumentException("retryTimesWhenSendFailed must be between 0 and " + MAX_RETRY_TIMES);
        }
    }

    public static ClickEventsRocketMqProperties defaults() {
        return new ClickEventsRocketMqProperties(
                "127.0.0.1:9876",
                "short-link-click-stats",
                "short-link-click-events-producer",
                Duration.ofMillis(1500),
                0,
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
