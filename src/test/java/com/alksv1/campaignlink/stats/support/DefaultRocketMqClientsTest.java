package com.alksv1.campaignlink.stats.support;

import com.alksv1.campaignlink.stats.config.StatsConfig;
import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefaultRocketMqClientsTest {

    @Test
    void configuresStartsSendsAndShutsDownDefaultProducerClient() throws Exception {
        StatsRocketMqProperties properties = new StatsRocketMqProperties(
                true,
                "rocketmq-namesrv:9876",
                "campaign-link-click-stats",
                "batch",
                "pg-test",
                "cg-test",
                true,
                Duration.ofMillis(1200),
                1,
                2,
                4,
                16,
                5,
                false
        );

        DefaultMQProducer mockProducer = mock(DefaultMQProducer.class);
        SendResult expectedResult = new SendResult();
        expectedResult.setSendStatus(SendStatus.SEND_OK);
        Message message = new Message("campaign-link-click-stats", "batch", "k1", new byte[]{1, 2});
        when(mockProducer.send(message, 1200L)).thenReturn(expectedResult);

        DefaultRocketMqProducerClient client = new DefaultRocketMqProducerClient(properties, group -> {
            assertThat(group).isEqualTo("pg-test");
            return mockProducer;
        });

        assertThatThrownBy(() -> client.send(message, 1200L))
                .isInstanceOf(IllegalStateException.class);

        client.start();
        client.start();
        assertThat(client.send(message, 1200L)).isSameAs(expectedResult);

        verify(mockProducer).setNamesrvAddr("rocketmq-namesrv:9876");
        verify(mockProducer).setSendMsgTimeout(1200);
        verify(mockProducer).setRetryTimesWhenSendFailed(1);
        verify(mockProducer).setRetryTimesWhenSendAsyncFailed(1);
        verify(mockProducer).setVipChannelEnabled(false);
        verify(mockProducer, times(1)).start();

        client.shutdown();
        client.shutdown();
        verify(mockProducer, times(1)).shutdown();
    }

    @Test
    void configuresStartsAndShutsDownDefaultConsumerClientAndStatsConfigFactories() throws Exception {
        StatsRocketMqProperties properties = new StatsRocketMqProperties(
                true,
                "rocketmq-namesrv:9876",
                "campaign-link-click-stats",
                "batch",
                "pg-test",
                "cg-test",
                true,
                Duration.ofMillis(1500),
                0,
                3,
                6,
                24,
                7,
                false
        );

        DefaultMQPushConsumer mockConsumer = mock(DefaultMQPushConsumer.class);
        MessageListenerConcurrently listener = (msgs, context) -> null;

        DefaultRocketMqConsumerClient client = new DefaultRocketMqConsumerClient(properties, group -> {
            assertThat(group).isEqualTo("cg-test");
            return mockConsumer;
        });

        client.start(listener);
        client.start(listener);

        verify(mockConsumer).setNamesrvAddr("rocketmq-namesrv:9876");
        verify(mockConsumer).setMessageModel(MessageModel.CLUSTERING);
        verify(mockConsumer).setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        verify(mockConsumer).setConsumeThreadMin(3);
        verify(mockConsumer).setConsumeThreadMax(6);
        verify(mockConsumer).setConsumeMessageBatchMaxSize(24);
        verify(mockConsumer).setMaxReconsumeTimes(7);
        verify(mockConsumer).setVipChannelEnabled(false);
        verify(mockConsumer).subscribe("campaign-link-click-stats", "batch");
        verify(mockConsumer).registerMessageListener(listener);
        verify(mockConsumer, times(1)).start();

        client.shutdown();
        client.shutdown();
        verify(mockConsumer, times(1)).shutdown();

        StatsConfig config = new StatsConfig();
        assertThat(config.rocketMqProducerClient(properties)).isInstanceOf(DefaultRocketMqProducerClient.class);
        assertThat(config.rocketMqConsumerClient(properties)).isInstanceOf(DefaultRocketMqConsumerClient.class);
    }
}
