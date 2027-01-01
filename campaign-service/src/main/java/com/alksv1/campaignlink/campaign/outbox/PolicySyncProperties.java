package com.alksv1.campaignlink.campaign.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

@ConfigurationProperties(prefix = "campaign.policy-sync")
public record PolicySyncProperties(
        @DefaultValue("http") String mode,
        @DefaultValue Executor executor,
        @DefaultValue RocketMq rocketmq
) {
    public PolicySyncProperties {
        mode = requireNonBlank(mode, "mode");
        executor = executor == null ? Executor.defaults() : executor;
        rocketmq = rocketmq == null ? RocketMq.defaults() : rocketmq;
        if ("rocketmq".equalsIgnoreCase(mode)
                && (rocketmq.namesrvAddr() == null || rocketmq.namesrvAddr().isBlank())) {
            throw new IllegalArgumentException("rocketmq.namesrvAddr must not be blank when policy-sync mode is rocketmq");
        }
    }

    public static PolicySyncProperties defaults() {
        return new PolicySyncProperties("http", Executor.defaults(), RocketMq.defaults());
    }

    public record Executor(
            @DefaultValue("2") int corePoolSize,
            @DefaultValue("4") int maxPoolSize,
            @DefaultValue("256") int queueCapacity,
            @DefaultValue("5") int awaitTerminationSeconds
    ) {
        public Executor {
            if (corePoolSize < 1) {
                throw new IllegalArgumentException("corePoolSize must be >= 1");
            }
            if (maxPoolSize < corePoolSize) {
                throw new IllegalArgumentException("maxPoolSize must be >= corePoolSize");
            }
            if (queueCapacity < 0) {
                throw new IllegalArgumentException("queueCapacity must be >= 0");
            }
            if (awaitTerminationSeconds < 0) {
                throw new IllegalArgumentException("awaitTerminationSeconds must be >= 0");
            }
        }

        public static Executor defaults() {
            return new Executor(2, 4, 256, 5);
        }
    }

    public record RocketMq(
            @DefaultValue("127.0.0.1:9876") String namesrvAddr,
            @DefaultValue("short-link-policy-sync") String topic,
            @DefaultValue("campaign-policy-producer") String producerGroup,
            @DefaultValue("2s") Duration sendTimeout,
            @DefaultValue("0") int retryTimesWhenSendFailed,
            @DefaultValue("false") boolean vipChannelEnabled
    ) {
        public RocketMq {
            namesrvAddr = namesrvAddr == null ? null : namesrvAddr.trim();
            topic = requireNonBlank(topic, "topic");
            producerGroup = requireNonBlank(producerGroup, "producerGroup");
            if (sendTimeout == null || sendTimeout.isZero() || sendTimeout.isNegative()) {
                throw new IllegalArgumentException("sendTimeout must be positive");
            }
            if (retryTimesWhenSendFailed < 0) {
                throw new IllegalArgumentException("retryTimesWhenSendFailed must be >= 0");
            }
        }

        public static RocketMq defaults() {
            return new RocketMq("127.0.0.1:9876", "short-link-policy-sync", "campaign-policy-producer",
                    Duration.ofSeconds(2), 0, false);
        }
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
