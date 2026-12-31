package com.alksv1.campaignlink.stats.support;

import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingException;

/**
 * RocketMQ 生产者客户端轻量抽象，隔离底层 {@code DefaultMQProducer} 以便单元测试确定性打桩。
 */
public interface RocketMqProducerClient {

    void start() throws MQClientException;

    SendResult send(Message message, long timeoutMillis)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException;

    void shutdown();
}
