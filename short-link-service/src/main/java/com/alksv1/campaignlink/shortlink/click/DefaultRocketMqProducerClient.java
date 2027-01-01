package com.alksv1.campaignlink.shortlink.click;

import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingException;

import java.util.Objects;
import java.util.function.Function;

public class DefaultRocketMqProducerClient implements RocketMqProducerClient {

    private final ClickEventsRocketMqProperties properties;
    private final Function<String, DefaultMQProducer> producerFactory;
    private volatile DefaultMQProducer producer;

    public DefaultRocketMqProducerClient(ClickEventsRocketMqProperties properties) {
        this(properties, DefaultMQProducer::new);
    }

    DefaultRocketMqProducerClient(
            ClickEventsRocketMqProperties properties,
            Function<String, DefaultMQProducer> producerFactory
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.producerFactory = Objects.requireNonNull(producerFactory, "producerFactory must not be null");
    }

    @Override
    public synchronized void start() throws MQClientException {
        if (this.producer != null) {
            return;
        }
        DefaultMQProducer newProducer = producerFactory.apply(properties.producerGroup());
        newProducer.setNamesrvAddr(properties.namesrvAddr());
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, properties.sendTimeout().toMillis()));
        newProducer.setSendMsgTimeout(timeoutMs);
        newProducer.setRetryTimesWhenSendFailed(properties.retryTimesWhenSendFailed());
        newProducer.setRetryTimesWhenSendAsyncFailed(properties.retryTimesWhenSendFailed());
        newProducer.setVipChannelEnabled(properties.vipChannelEnabled());
        newProducer.start();
        this.producer = newProducer;
    }

    @Override
    public SendResult send(Message message, long timeoutMillis)
            throws MQClientException, RemotingException, MQBrokerException, InterruptedException {
        DefaultMQProducer activeProducer = this.producer;
        if (activeProducer == null) {
            throw new IllegalStateException("RocketMQ producer has not been started");
        }
        return activeProducer.send(message, timeoutMillis);
    }

    @Override
    public synchronized void shutdown() {
        DefaultMQProducer activeProducer = this.producer;
        if (activeProducer != null) {
            this.producer = null;
            activeProducer.shutdown();
        }
    }
}
