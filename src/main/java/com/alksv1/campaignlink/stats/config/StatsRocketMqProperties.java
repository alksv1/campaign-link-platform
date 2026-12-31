package com.alksv1.campaignlink.stats.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/**
 * RocketMQ 异步点击统计生产/消费管道配置。
 *
 * <p>默认 {@code enabled=false}，保持单元测试和无 Broker 的本地开发直接使用 {@code DirectClickBatchDispatcher}；
 * 开启后通过纯 Java 客户端 {@code rocketmq-client}（兼容 Spring Boot 4）将分钟级点击聚合批次异步解耦至
 * RocketMQ Topic，并由幂等消费者落入 {@code click_stats_minute}。</p>
 */
@Validated
@ConfigurationProperties(prefix = "campaign-link.stats.rocketmq")
public record StatsRocketMqProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("127.0.0.1:9876") String namesrvAddr,
        @DefaultValue("campaign-link-click-stats") @NotBlank String topic,
        @DefaultValue("batch") @NotBlank String tag,
        @DefaultValue("campaign-link-stats-producer") @NotBlank String producerGroup,
        @DefaultValue("campaign-link-stats-consumer") @NotBlank String consumerGroup,
        @DefaultValue("true") boolean consumerEnabled,
        @DefaultValue("1500ms") @NotNull Duration sendTimeout,
        @DefaultValue("0") @Min(0) @Max(5) int retryTimesWhenSendFailed,
        @DefaultValue("2") @Min(1) int consumeThreadMin,
        @DefaultValue("4") @Min(1) int consumeThreadMax,
        @DefaultValue("16") @Min(1) int consumeBatchMaxSize,
        @DefaultValue("5") @Min(0) int maxReconsumeTimes,
        @DefaultValue("false") boolean vipChannelEnabled
) {

    public static final String DEFAULT_NAMESRV_ADDR = "127.0.0.1:9876";
    public static final String DEFAULT_TOPIC = "campaign-link-click-stats";
    public static final String DEFAULT_TAG = "batch";
    public static final String DEFAULT_PRODUCER_GROUP = "campaign-link-stats-producer";
    public static final String DEFAULT_CONSUMER_GROUP = "campaign-link-stats-consumer";
    public static final Duration DEFAULT_SEND_TIMEOUT = Duration.ofMillis(1500);
    public static final int DEFAULT_RETRY_TIMES_WHEN_SEND_FAILED = 0;
    public static final int MAX_RETRY_TIMES_WHEN_SEND_FAILED = 5;
    public static final int DEFAULT_CONSUME_THREAD_MIN = 2;
    public static final int DEFAULT_CONSUME_THREAD_MAX = 4;
    public static final int DEFAULT_CONSUME_BATCH_MAX_SIZE = 16;
    public static final int DEFAULT_MAX_RECONSUME_TIMES = 5;

    public StatsRocketMqProperties {
        namesrvAddr = namesrvAddr == null ? null : namesrvAddr.trim();
        if (enabled && (namesrvAddr == null || namesrvAddr.isBlank())) {
            throw new IllegalArgumentException("namesrvAddr must not be blank when RocketMQ is enabled");
        }
        topic = requireNonBlank(topic, "topic");
        tag = requireNonBlank(tag, "tag");
        producerGroup = requireNonBlank(producerGroup, "producerGroup");
        consumerGroup = requireNonBlank(consumerGroup, "consumerGroup");

        if (sendTimeout == null || sendTimeout.isZero() || sendTimeout.isNegative()) {
            throw new IllegalArgumentException("sendTimeout must be a positive duration");
        }
        if (retryTimesWhenSendFailed < 0 || retryTimesWhenSendFailed > MAX_RETRY_TIMES_WHEN_SEND_FAILED) {
            throw new IllegalArgumentException(
                    "retryTimesWhenSendFailed must be between 0 and " + MAX_RETRY_TIMES_WHEN_SEND_FAILED
            );
        }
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

    public static StatsRocketMqProperties defaults() {
        return new StatsRocketMqProperties(
                false,
                DEFAULT_NAMESRV_ADDR,
                DEFAULT_TOPIC,
                DEFAULT_TAG,
                DEFAULT_PRODUCER_GROUP,
                DEFAULT_CONSUMER_GROUP,
                true,
                DEFAULT_SEND_TIMEOUT,
                DEFAULT_RETRY_TIMES_WHEN_SEND_FAILED,
                DEFAULT_CONSUME_THREAD_MIN,
                DEFAULT_CONSUME_THREAD_MAX,
                DEFAULT_CONSUME_BATCH_MAX_SIZE,
                DEFAULT_MAX_RECONSUME_TIMES,
                false
        );
    }

    public static StatsRocketMqProperties enabledDefaults() {
        return new StatsRocketMqProperties(
                true,
                DEFAULT_NAMESRV_ADDR,
                DEFAULT_TOPIC,
                DEFAULT_TAG,
                DEFAULT_PRODUCER_GROUP,
                DEFAULT_CONSUMER_GROUP,
                true,
                DEFAULT_SEND_TIMEOUT,
                DEFAULT_RETRY_TIMES_WHEN_SEND_FAILED,
                DEFAULT_CONSUME_THREAD_MIN,
                DEFAULT_CONSUME_THREAD_MAX,
                DEFAULT_CONSUME_BATCH_MAX_SIZE,
                DEFAULT_MAX_RECONSUME_TIMES,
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
