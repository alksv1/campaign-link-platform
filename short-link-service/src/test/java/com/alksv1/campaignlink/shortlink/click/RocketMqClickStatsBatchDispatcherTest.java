package com.alksv1.campaignlink.shortlink.click;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import com.alksv1.campaignlink.shortlink.messaging.JsonMessageCodec;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RocketMqClickStatsBatchDispatcherTest {

    @Test
    void publishesToConfiguredTopicWithBizTypeAsRocketMqTagAndBatchIdAsKey() throws Exception {
        JsonMessageCodec codec = new JsonMessageCodec(JsonMapper.builder().build());
        RocketMqProducerClient producerClient = mock(RocketMqProducerClient.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ClickEventsRocketMqProperties props = ClickEventsRocketMqProperties.defaults();

        SendResult ok = new SendResult();
        ok.setSendStatus(SendStatus.SEND_OK);
        when(producerClient.send(any(Message.class), anyLong())).thenReturn(ok);

        ClickStatsBatchMessage batch = new ClickStatsBatchMessage(
                "batch-uuid-1",
                "default",
                "MARKETING",
                Instant.parse("2026-06-15T10:00:00Z"),
                List.of(new ClickStatsBucketItem("AbCd1234", "camp-1", LocalDateTime.of(2026, 6, 15, 10, 0), "MOBILE", "WECHAT", 7L))
        );

        try (RocketMqClickStatsBatchDispatcher dispatcher = new RocketMqClickStatsBatchDispatcher(
                props, codec, producerClient, registry
        )) {
            assertThat(dispatcher.getPhase()).isEqualTo(RocketMqClickStatsBatchDispatcher.LIFECYCLE_PHASE);
            assertThatThrownBy(() -> dispatcher.dispatch(batch)).isInstanceOf(IllegalStateException.class);

            dispatcher.start();
            assertThat(dispatcher.isRunning()).isTrue();
            dispatcher.dispatch(batch);

            ArgumentCaptor<Message> msgCaptor = ArgumentCaptor.forClass(Message.class);
            verify(producerClient).send(msgCaptor.capture(), anyLong());
            Message sent = msgCaptor.getValue();
            assertThat(sent.getTopic()).isEqualTo("short-link-click-stats");
            assertThat(sent.getTags()).isEqualTo("MARKETING");
            assertThat(sent.getKeys()).isEqualTo("batch-uuid-1");

            ClickStatsBatchMessage decoded = codec.decode(sent.getBody(), ClickStatsBatchMessage.class);
            assertThat(decoded).isEqualTo(batch);

            // Non-SEND_OK fails
            SendResult flushTimeout = new SendResult();
            flushTimeout.setSendStatus(SendStatus.FLUSH_DISK_TIMEOUT);
            when(producerClient.send(any(Message.class), anyLong())).thenReturn(flushTimeout);
            assertThatThrownBy(() -> dispatcher.dispatch(batch)).isInstanceOf(IllegalStateException.class);

            // Transport error fails
            org.mockito.Mockito.doThrow(new MQClientException("err", null))
                    .when(producerClient).send(any(Message.class), anyLong());
            assertThatThrownBy(() -> dispatcher.dispatch(batch)).isInstanceOf(IllegalStateException.class);

            // InterruptedException restores interrupt flag
            org.mockito.Mockito.doThrow(new InterruptedException("interrupted"))
                    .when(producerClient).send(any(Message.class), anyLong());
            assertThatThrownBy(() -> dispatcher.dispatch(batch)).isInstanceOf(IllegalStateException.class);
            assertThat(Thread.interrupted()).isTrue();

            // Null batch rejected
            assertThatThrownBy(() -> dispatcher.dispatch(null)).isInstanceOf(IllegalArgumentException.class);
        }

        verify(producerClient).shutdown();
        assertThat(registry.get(RocketMqClickStatsBatchDispatcher.PRODUCE_METRIC)
                .tag("result", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(RocketMqClickStatsBatchDispatcher.PRODUCE_METRIC)
                .tag("result", "failed").counter().count()).isEqualTo(4.0);

        // Start failure wrapped in IllegalStateException
        RocketMqProducerClient failingStartClient = mock(RocketMqProducerClient.class);
        org.mockito.Mockito.doThrow(new MQClientException("start fail", null)).when(failingStartClient).start();
        RocketMqClickStatsBatchDispatcher failingDispatcher = new RocketMqClickStatsBatchDispatcher(
                props, codec, failingStartClient, new SimpleMeterRegistry()
        );
        assertThatThrownBy(failingDispatcher::start).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void configuresStartsSendsAndShutsDownDefaultProducerClient() throws Exception {
        ClickEventsRocketMqProperties props = new ClickEventsRocketMqProperties(
                "namesrv:9876", "short-link-click-stats", "pg-shortlink", Duration.ofMillis(1200), 1, false
        );
        DefaultMQProducer mockProducer = mock(DefaultMQProducer.class);
        SendResult ok = new SendResult();
        ok.setSendStatus(SendStatus.SEND_OK);
        Message message = new Message("short-link-click-stats", "MARKETING", "b1", new byte[]{1});
        when(mockProducer.send(message, 1200L)).thenReturn(ok);

        DefaultRocketMqProducerClient client = new DefaultRocketMqProducerClient(props, group -> {
            assertThat(group).isEqualTo("pg-shortlink");
            return mockProducer;
        });

        assertThatThrownBy(() -> client.send(message, 1200L)).isInstanceOf(IllegalStateException.class);
        client.start();
        client.start();
        assertThat(client.send(message, 1200L)).isSameAs(ok);
        verify(mockProducer).setNamesrvAddr("namesrv:9876");
        verify(mockProducer).setSendMsgTimeout(1200);
        verify(mockProducer).setRetryTimesWhenSendFailed(1);
        verify(mockProducer).setRetryTimesWhenSendAsyncFailed(1);
        verify(mockProducer).setVipChannelEnabled(false);
        verify(mockProducer, times(1)).start();

        client.shutdown();
        client.shutdown();
        verify(mockProducer, times(1)).shutdown();

        assertThat(new ClickEventsConfig().rocketMqProducerClient(props)).isInstanceOf(DefaultRocketMqProducerClient.class);
    }
}
