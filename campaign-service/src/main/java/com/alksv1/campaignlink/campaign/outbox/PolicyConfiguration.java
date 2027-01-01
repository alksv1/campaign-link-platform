package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.link.ShortLinkInternalClient;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

@Configuration
@EnableConfigurationProperties(PolicySyncProperties.class)
public class PolicyConfiguration {
    public static final int PRODUCER_LIFECYCLE_PHASE = -100;

    @Bean
    ThreadPoolTaskExecutor policyExecutor(PolicySyncProperties properties) {
        var config = properties.executor();
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("policy-relay-");
        executor.setCorePoolSize(config.corePoolSize());
        executor.setMaxPoolSize(config.maxPoolSize());
        executor.setQueueCapacity(config.queueCapacity());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(config.awaitTerminationSeconds());
        return executor;
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "http", matchIfMissing = true)
    PolicyPublisher httpPublisher(ShortLinkInternalClient client) {
        return message -> client.sync(new BatchSyncPolicyRequest(message.appId(), message.bizType(), message.bizId(),
                message.syncVersion(), message.policyStatus(), message.validFrom(), message.validUntil(),
                message.updateWindow()));
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    RocketMqPolicyPublisher rocketPublisher(PolicySyncProperties properties, ObjectMapper json) {
        return new RocketMqPolicyPublisher(properties.rocketmq(), json);
    }

    public static class RocketMqPolicyPublisher implements PolicyPublisher, SmartLifecycle {
        private static final Logger log = LoggerFactory.getLogger(RocketMqPolicyPublisher.class);
        private final PolicySyncProperties.RocketMq config;
        private final ObjectMapper json;
        private final Function<String, DefaultMQProducer> producerFactory;
        private final Object lifecycleLock = new Object();
        private final AtomicBoolean running = new AtomicBoolean(false);
        private volatile DefaultMQProducer producer;

        RocketMqPolicyPublisher(PolicySyncProperties.RocketMq config, ObjectMapper json) {
            this(config, json, DefaultMQProducer::new);
        }

        RocketMqPolicyPublisher(PolicySyncProperties.RocketMq config, ObjectMapper json,
                                Function<String, DefaultMQProducer> producerFactory) {
            this.config = Objects.requireNonNull(config, "config must not be null");
            if (config.namesrvAddr() == null || config.namesrvAddr().isBlank()) {
                throw new IllegalArgumentException("namesrvAddr must not be blank");
            }
            this.json = Objects.requireNonNull(json, "json must not be null");
            this.producerFactory = Objects.requireNonNull(producerFactory, "producerFactory must not be null");
        }

        @Override
        public void publish(BizPolicySyncMessage event) throws Exception {
            DefaultMQProducer activeProducer = this.producer;
            if (!running.get() || activeProducer == null) {
                throw new IllegalStateException("Policy RocketMQ producer is not running");
            }
            var message = new Message(config.topic(), event.bizType(), event.eventId(),
                    json.writeValueAsBytes(event));
            long timeoutMs = Math.max(1L, config.sendTimeout().toMillis());
            var result = activeProducer.send(message, timeoutMs);
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("Policy send failed: "
                        + (result == null ? null : result.getSendStatus()));
            }
        }

        @Override
        public void start() {
            synchronized (lifecycleLock) {
                if (running.get()) {
                    return;
                }
                DefaultMQProducer newProducer = producerFactory.apply(config.producerGroup());
                newProducer.setNamesrvAddr(config.namesrvAddr());
                int timeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, config.sendTimeout().toMillis()));
                newProducer.setSendMsgTimeout(timeoutMs);
                newProducer.setRetryTimesWhenSendFailed(config.retryTimesWhenSendFailed());
                newProducer.setRetryTimesWhenSendAsyncFailed(config.retryTimesWhenSendFailed());
                newProducer.setVipChannelEnabled(config.vipChannelEnabled());
                try {
                    newProducer.start();
                } catch (MQClientException failure) {
                    throw new IllegalStateException("Failed to start RocketMQ policy producer", failure);
                }
                this.producer = newProducer;
                running.set(true);
                log.info("RocketMQ policy producer started: group={}, namesrv={}, topic={}",
                        config.producerGroup(), config.namesrvAddr(), config.topic());
            }
        }

        @Override
        public void stop() {
            synchronized (lifecycleLock) {
                if (!running.getAndSet(false)) {
                    return;
                }
                DefaultMQProducer activeProducer = this.producer;
                this.producer = null;
                if (activeProducer != null) {
                    activeProducer.shutdown();
                }
                log.info("RocketMQ policy producer stopped: group={}, topic={}",
                        config.producerGroup(), config.topic());
            }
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
