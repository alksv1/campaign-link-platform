package com.alksv1.campaignlink.shortlink.sync;

import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;

public interface RocketMqConsumerClient {

    void start(MessageListenerConcurrently listener) throws MQClientException;

    void shutdown();
}
