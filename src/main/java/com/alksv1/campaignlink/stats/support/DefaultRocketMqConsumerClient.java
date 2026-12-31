package com.alksv1.campaignlink.stats.support;

import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;

import java.util.Objects;
import java.util.function.Function;

/**
 * 基于 Apache RocketMQ 官方纯 Java 客户端 {@link DefaultMQPushConsumer} 的默认消费者实现。
 */
public class DefaultRocketMqConsumerClient implements RocketMqConsumerClient {

    private final StatsRocketMqProperties properties;
    private final Function<String, DefaultMQPushConsumer> consumerFactory;
    private volatile DefaultMQPushConsumer consumer;

    public DefaultRocketMqConsumerClient(StatsRocketMqProperties properties) {
        this(properties, DefaultMQPushConsumer::new);
    }

    DefaultRocketMqConsumerClient(
            StatsRocketMqProperties properties,
            Function<String, DefaultMQPushConsumer> consumerFactory
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.consumerFactory = Objects.requireNonNull(consumerFactory, "consumerFactory must not be null");
    }

    @Override
    public synchronized void start(MessageListenerConcurrently listener) throws MQClientException {
        Objects.requireNonNull(listener, "listener must not be null");
        if (this.consumer != null) {
            return;
        }
        DefaultMQPushConsumer newConsumer = consumerFactory.apply(properties.consumerGroup());
        newConsumer.setNamesrvAddr(properties.namesrvAddr());
        newConsumer.setMessageModel(MessageModel.CLUSTERING);
        newConsumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        newConsumer.setConsumeThreadMin(properties.consumeThreadMin());
        newConsumer.setConsumeThreadMax(properties.consumeThreadMax());
        newConsumer.setConsumeMessageBatchMaxSize(properties.consumeBatchMaxSize());
        newConsumer.setMaxReconsumeTimes(properties.maxReconsumeTimes());
        newConsumer.setVipChannelEnabled(properties.vipChannelEnabled());
        newConsumer.subscribe(properties.topic(), properties.tag());
        newConsumer.registerMessageListener(listener);
        newConsumer.start();
        this.consumer = newConsumer;
    }

    @Override
    public synchronized void shutdown() {
        DefaultMQPushConsumer activeConsumer = this.consumer;
        if (activeConsumer != null) {
            this.consumer = null;
            activeConsumer.shutdown();
        }
    }
}
