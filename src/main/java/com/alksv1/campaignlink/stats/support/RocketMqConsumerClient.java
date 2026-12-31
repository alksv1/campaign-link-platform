package com.alksv1.campaignlink.stats.support;

import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;

/**
 * RocketMQ 消费者客户端轻量抽象，隔离底层 {@code DefaultMQPushConsumer} 以便单元测试确定性打桩。
 */
public interface RocketMqConsumerClient {

    void start(MessageListenerConcurrently listener) throws MQClientException;

    void shutdown();
}
