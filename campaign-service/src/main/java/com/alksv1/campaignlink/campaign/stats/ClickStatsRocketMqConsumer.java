package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.*;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties.class)
@ConditionalOnProperty(name = "campaign.stats.rocketmq.enabled", havingValue = "true")
public class ClickStatsRocketMqConsumer implements MessageListenerConcurrently, SmartLifecycle, AutoCloseable {
    public static final int CONSUMER_LIFECYCLE_PHASE = 100;

    private static final Logger log = LoggerFactory.getLogger(ClickStatsRocketMqConsumer.class);

    @ConfigurationProperties(prefix = "campaign.stats.rocketmq")
    public record ClickStatsRocketMqProperties(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("127.0.0.1:9876") String namesrvAddr,
            @DefaultValue("short-link-click-stats") String topic,
            @DefaultValue("campaign-click-stats-consumer") String consumerGroup,
            @DefaultValue("MARKETING") String tag,
            @DefaultValue("2") int consumeThreadMin,
            @DefaultValue("4") int consumeThreadMax,
            @DefaultValue("16") int consumeBatchMaxSize,
            @DefaultValue("false") boolean vipChannelEnabled
    ) {
        public ClickStatsRocketMqProperties {
            namesrvAddr = requireNonBlank(namesrvAddr, "namesrvAddr");
            topic = requireNonBlank(topic, "topic");
            consumerGroup = requireNonBlank(consumerGroup, "consumerGroup");
            tag = requireNonBlank(tag, "tag");
            if (consumeThreadMin < 1) {
                throw new IllegalArgumentException("consumeThreadMin must be at least 1");
            }
            if (consumeThreadMax < consumeThreadMin) {
                throw new IllegalArgumentException("consumeThreadMax must be greater than or equal to consumeThreadMin");
            }
            if (consumeBatchMaxSize < 1) {
                throw new IllegalArgumentException("consumeBatchMaxSize must be at least 1");
            }
        }

        public static ClickStatsRocketMqProperties defaults() {
            return new ClickStatsRocketMqProperties(
                    true,
                    "127.0.0.1:9876",
                    "short-link-click-stats",
                    "campaign-click-stats-consumer",
                    "MARKETING",
                    2,
                    4,
                    16,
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

    private final ObjectMapper json;
    private final ClickStatsService stats;
    private final ClickStatsRocketMqProperties properties;
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile DefaultMQPushConsumer consumer;

    public ClickStatsRocketMqConsumer(ObjectMapper json, ClickStatsService stats,
                                      ClickStatsRocketMqProperties properties) {
        this.json = Objects.requireNonNull(json, "json must not be null");
        this.stats = Objects.requireNonNull(stats, "stats must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    DefaultMQPushConsumer createConsumer() throws MQClientException {
        var pushConsumer = new DefaultMQPushConsumer(properties.consumerGroup());
        pushConsumer.setNamesrvAddr(properties.namesrvAddr());
        pushConsumer.setVipChannelEnabled(properties.vipChannelEnabled());
        pushConsumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        pushConsumer.setConsumeThreadMin(properties.consumeThreadMin());
        pushConsumer.setConsumeThreadMax(properties.consumeThreadMax());
        pushConsumer.setConsumeMessageBatchMaxSize(properties.consumeBatchMaxSize());
        pushConsumer.subscribe(properties.topic(), properties.tag());
        pushConsumer.registerMessageListener(this);
        return pushConsumer;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            try {
                DefaultMQPushConsumer pushConsumer = createConsumer();
                pushConsumer.start();
                this.consumer = pushConsumer;
                running.set(true);
                log.info("RocketMQ click stats consumer started: consumerGroup={}, namesrvAddr={}, topic={}, tag={}",
                        properties.consumerGroup(), properties.namesrvAddr(), properties.topic(), properties.tag());
            } catch (MQClientException exception) {
                throw new IllegalStateException("Failed to start RocketMQ click stats consumer", exception);
            }
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (!running.getAndSet(false)) {
                return;
            }
            DefaultMQPushConsumer activeConsumer = this.consumer;
            this.consumer = null;
            if (activeConsumer != null) {
                activeConsumer.shutdown();
            }
            log.info("RocketMQ click stats consumer stopped: consumerGroup={}, topic={}",
                    properties.consumerGroup(), properties.topic());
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
        return CONSUMER_LIFECYCLE_PHASE;
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        for (int index = 0; index < messages.size(); index++) {
            MessageExt message = messages.get(index);
            ClickStatsBatchMessage batch;
            try {
                batch = Objects.requireNonNull(json.readValue(message.getBody(), ClickStatsBatchMessage.class));
            } catch (RuntimeException malformed) {
                log.warn("Skipping malformed click batch at index {}", index, malformed);
                continue;
            }
            try {
                stats.consume(batch);
            } catch (RuntimeException transientFailure) {
                log.warn("Retrying click batch {}", batch.batchId(), transientFailure);
                if (index > 0 && context != null) {
                    context.setAckIndex(index - 1);
                    return CONSUME_SUCCESS;
                }
                return RECONSUME_LATER;
            }
        }
        return CONSUME_SUCCESS;
    }
}
