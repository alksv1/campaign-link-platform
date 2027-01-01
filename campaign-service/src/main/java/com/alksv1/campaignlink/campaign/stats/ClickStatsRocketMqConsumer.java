package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;

@Component
@ConditionalOnProperty(name = "campaign.stats.rocketmq.enabled", havingValue = "true")
public class ClickStatsRocketMqConsumer implements MessageListenerConcurrently, SmartLifecycle {
    public static final int LIFECYCLE_PHASE = SmartLifecycle.DEFAULT_PHASE - 2048;

    private static final Logger log = LoggerFactory.getLogger(ClickStatsRocketMqConsumer.class);
    private final ClickStatsRocketMqProperties properties;
    private final ObjectMapper json;
    private final ClickStatsService stats;
    private final Function<String, DefaultMQPushConsumer> consumerFactory;
    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile DefaultMQPushConsumer consumer;

    @Autowired
    public ClickStatsRocketMqConsumer(ClickStatsRocketMqProperties properties, ObjectMapper json,
                                      ClickStatsService stats) {
        this(properties, json, stats, DefaultMQPushConsumer::new);
    }

    ClickStatsRocketMqConsumer(ClickStatsRocketMqProperties properties, ObjectMapper json, ClickStatsService stats,
                               Function<String, DefaultMQPushConsumer> consumerFactory) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.json = Objects.requireNonNull(json, "json must not be null");
        this.stats = Objects.requireNonNull(stats, "stats must not be null");
        this.consumerFactory = Objects.requireNonNull(consumerFactory, "consumerFactory must not be null");
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            DefaultMQPushConsumer newConsumer = consumerFactory.apply(properties.consumerGroup());
            newConsumer.setNamesrvAddr(properties.namesrvAddr());
            newConsumer.setMessageModel(MessageModel.CLUSTERING);
            newConsumer.setVipChannelEnabled(properties.vipChannelEnabled());
            newConsumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
            newConsumer.setConsumeThreadMin(properties.consumeThreadMin());
            newConsumer.setConsumeThreadMax(properties.consumeThreadMax());
            newConsumer.setConsumeMessageBatchMaxSize(properties.consumeBatchMaxSize());
            newConsumer.setMaxReconsumeTimes(properties.maxReconsumeTimes());
            try {
                newConsumer.subscribe(properties.topic(), properties.tag());
                newConsumer.registerMessageListener(this);
                newConsumer.start();
            } catch (MQClientException failure) {
                throw new IllegalStateException("Failed to start RocketMQ click stats consumer", failure);
            }
            this.consumer = newConsumer;
            running.set(true);
            log.info("RocketMQ click stats consumer started: group={}, namesrv={}, topic={}, tag={}",
                    properties.consumerGroup(), properties.namesrvAddr(), properties.topic(), properties.tag());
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
            log.info("RocketMQ click stats consumer stopped: group={}, topic={}",
                    properties.consumerGroup(), properties.topic());
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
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
