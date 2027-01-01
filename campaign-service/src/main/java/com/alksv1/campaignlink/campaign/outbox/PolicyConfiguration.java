package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.link.ShortLinkInternalClient;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

@Configuration
@EnableConfigurationProperties(PolicyConfiguration.PolicySyncRocketMqProperties.class)
public class PolicyConfiguration {
    public static final int PRODUCER_LIFECYCLE_PHASE = -100;

    @ConfigurationProperties(prefix = "campaign.policy-sync.rocketmq")
    public record PolicySyncRocketMqProperties(
            @DefaultValue("127.0.0.1:9876") String namesrvAddr,
            @DefaultValue("short-link-policy-sync") String topic,
            @DefaultValue("campaign-policy-producer") String producerGroup,
            @DefaultValue("2000") long sendTimeoutMs,
            @DefaultValue("0") int retryTimesWhenSendFailed,
            @DefaultValue("false") boolean vipChannelEnabled
    ) {
        public PolicySyncRocketMqProperties {
            namesrvAddr = requireNonBlank(namesrvAddr, "namesrvAddr");
            topic = requireNonBlank(topic, "topic");
            producerGroup = requireNonBlank(producerGroup, "producerGroup");
            if (sendTimeoutMs <= 0) {
                throw new IllegalArgumentException("sendTimeoutMs must be positive");
            }
            if (retryTimesWhenSendFailed < 0) {
                throw new IllegalArgumentException("retryTimesWhenSendFailed must not be negative");
            }
        }

        public static PolicySyncRocketMqProperties defaults() {
            return new PolicySyncRocketMqProperties(
                    "127.0.0.1:9876",
                    "short-link-policy-sync",
                    "campaign-policy-producer",
                    2000L,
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

    @Bean
    ThreadPoolTaskExecutor policyExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("policy-relay-");
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(256);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        return executor;
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "http", matchIfMissing = true)
    PolicyPublisher httpPublisher(ShortLinkInternalClient client) {
        return message -> client.sync(new BatchSyncPolicyRequest(message.appId(), message.bizType(), message.bizId(),
                message.syncVersion(), message.policyStatus(), message.validFrom(), message.validUntil(),
                message.updateWindow()));
    }

    @Bean(destroyMethod = "")
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    DefaultMQProducer producer(PolicySyncRocketMqProperties properties) {
        var producer = new DefaultMQProducer(properties.producerGroup());
        producer.setNamesrvAddr(properties.namesrvAddr());
        producer.setVipChannelEnabled(properties.vipChannelEnabled());
        producer.setRetryTimesWhenSendFailed(properties.retryTimesWhenSendFailed());
        producer.setSendMsgTimeout((int) Math.min(Integer.MAX_VALUE, properties.sendTimeoutMs()));
        return producer;
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    PolicyProducerLifecycle policyProducerLifecycle(DefaultMQProducer producer,
                                                    PolicySyncRocketMqProperties properties) {
        return new PolicyProducerLifecycle(producer, properties);
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    PolicyPublisher rocketPublisher(DefaultMQProducer producer, ObjectMapper json,
                                    PolicySyncRocketMqProperties properties) {
        return event -> {
            var message = new Message(properties.topic(), event.bizType(), event.eventId(),
                    json.writeValueAsBytes(event));
            var result = producer.send(message, properties.sendTimeoutMs());
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("Policy send failed: "
                        + (result == null ? null : result.getSendStatus()));
            }
        };
    }

    public static final class PolicyProducerLifecycle implements SmartLifecycle, AutoCloseable {
        private static final Logger log = LoggerFactory.getLogger(PolicyProducerLifecycle.class);
        private final DefaultMQProducer producer;
        private final PolicySyncRocketMqProperties properties;
        private final Object lifecycleLock = new Object();
        private final AtomicBoolean running = new AtomicBoolean(false);

        public PolicyProducerLifecycle(DefaultMQProducer producer, PolicySyncRocketMqProperties properties) {
            this.producer = Objects.requireNonNull(producer, "producer must not be null");
            this.properties = Objects.requireNonNull(properties, "properties must not be null");
        }

        @Override
        public void start() {
            synchronized (lifecycleLock) {
                if (running.get()) {
                    return;
                }
                try {
                    producer.start();
                    running.set(true);
                    log.info("RocketMQ policy producer started: producerGroup={}, namesrvAddr={}, topic={}, sendTimeoutMs={}",
                            properties.producerGroup(), properties.namesrvAddr(),
                            properties.topic(), properties.sendTimeoutMs());
                } catch (MQClientException exception) {
                    throw new IllegalStateException("Failed to start RocketMQ policy producer", exception);
                }
            }
        }

        @Override
        public void stop() {
            synchronized (lifecycleLock) {
                if (!running.getAndSet(false)) {
                    return;
                }
                producer.shutdown();
                log.info("RocketMQ policy producer stopped: producerGroup={}, topic={}",
                        properties.producerGroup(), properties.topic());
            }
        }

        @Override
        public void close() {
            stop();
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        @Override
        public int getPhase() {
            return PRODUCER_LIFECYCLE_PHASE;
        }
    }
}
