package com.alksv1.campaignlink.shortlink.sync;

import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;

import java.util.Objects;
import java.util.function.Function;

public class DefaultRocketMqConsumerClient implements RocketMqConsumerClient {

    private final PolicySyncRocketMqProperties properties;
    private final Function<String, DefaultMQPushConsumer> consumerFactory;
    private volatile DefaultMQPushConsumer consumer;

    public DefaultRocketMqConsumerClient(PolicySyncRocketMqProperties properties) {
        this(properties, DefaultMQPushConsumer::new);
    }

    DefaultRocketMqConsumerClient(
            PolicySyncRocketMqProperties properties,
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
