package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.campaign.outbox.PolicyConfiguration;
import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ClickStatsRocketMqConsumerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ClickStatsService stats = mock(ClickStatsService.class);
    private final ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());

    @Test
    void configuresConsumerFromPropertiesAndManagesSmartLifecycle() throws Exception {
        var client = mock(DefaultMQPushConsumer.class);
        var group = new AtomicReference<String>();
        var props = new ClickStatsRocketMqProperties(
                true,
                "mq-host:9876",
                "custom-click-topic",
                "CUSTOM_TAG",
                "custom-click-group",
                3,
                6,
                32,
                7,
                true
        );
        var consumer = new ClickStatsRocketMqConsumer(props, json, stats, consumerGroup -> {
            group.set(consumerGroup);
            return client;
        });

        assertThat(consumer.isRunning()).isFalse();
        assertThat(consumer.getPhase()).isEqualTo(ClickStatsRocketMqConsumer.LIFECYCLE_PHASE);
        assertThat(consumer.getPhase()).isGreaterThan(PolicyConfiguration.PRODUCER_LIFECYCLE_PHASE);

        consumer.start();
        consumer.start();
        assertThat(consumer.isRunning()).isTrue();
        assertThat(group.get()).isEqualTo("custom-click-group");
        verify(client).setNamesrvAddr("mq-host:9876");
        verify(client).setMessageModel(MessageModel.CLUSTERING);
        verify(client).setVipChannelEnabled(true);
        verify(client).setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        verify(client).setConsumeThreadMin(3);
        verify(client).setConsumeThreadMax(6);
        verify(client).setConsumeMessageBatchMaxSize(32);
        verify(client).setMaxReconsumeTimes(7);
        verify(client).subscribe("custom-click-topic", "CUSTOM_TAG");
        verify(client).registerMessageListener(consumer);
        verify(client, times(1)).start();

        consumer.stop();
        consumer.stop();
        assertThat(consumer.isRunning()).isFalse();
        verify(client, times(1)).shutdown();
    }

    @Test
    void retriesFirstFailureButAcknowledgesExactlyProcessedPrefix() {
        var consumer = new ClickStatsRocketMqConsumer(ClickStatsRocketMqProperties.enabledDefaults(), json, stats);
        var first = message("first");
        var failed = message("failed");
        var last = message("last");
        var malformed = new MessageExt();
        malformed.setBody(new byte[]{1});
        doThrow(new IllegalStateException("database unavailable")).when(stats)
                .consume(argThat(batch -> batch.batchId().equals("failed")));
        assertThat(consumer.consumeMessage(List.of(failed), context)).isEqualTo(RECONSUME_LATER);
        assertThat(consumer.consumeMessage(List.of(first, malformed, failed, last), context)).isEqualTo(CONSUME_SUCCESS);
        assertThat(context.getAckIndex()).isEqualTo(1);
        verify(stats, times(3)).consume(any());
        assertThat(consumer.consumeMessage(List.of(malformed, last), context)).isEqualTo(CONSUME_SUCCESS);
    }

    @Test
    void validatesPropertiesGuards() {
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(true, " ", "t", "MARKETING", "g", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", " ", "MARKETING", "g", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", " ", "g", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", "MARKETING", " ", 1, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", "MARKETING", "g", 0, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", "MARKETING", "g", 4, 2, 4, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", "MARKETING", "g", 1, 2, 0, 1, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqProperties(false, "", "t", "MARKETING", "g", 1, 2, 4, -1, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private MessageExt message(String id) {
        var bucket = new ClickStatsBucketItem("AbCd1234", "1", LocalDateTime.now(), "BOT", "CURL", 1);
        var batch = new ClickStatsBatchMessage(id, "default", "MARKETING", Instant.now(), List.of(bucket));
        var message = new MessageExt();
        message.setBody(json.writeValueAsBytes(batch));
        return message;
    }
}
