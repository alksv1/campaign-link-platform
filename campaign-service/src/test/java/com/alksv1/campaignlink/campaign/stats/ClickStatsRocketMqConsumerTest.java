package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.campaign.outbox.OutboxRelayScheduler;
import com.alksv1.campaignlink.campaign.outbox.PolicyConfiguration;
import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.common.event.ClickStatsBucketItem;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ClickStatsRocketMqConsumerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ClickStatsService stats = mock(ClickStatsService.class);
    private final ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
            json, stats, ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties.defaults());
    private final ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());

    @Test
    void subscribesOnlyToMarketingClicksWithDefaultAndExternalizedProperties() throws Exception {
        try (var construction = mockConstruction(DefaultMQPushConsumer.class)) {
            var client = consumer.createConsumer();
            assertThat(construction.constructed()).containsExactly(client);
            verify(client).setNamesrvAddr("127.0.0.1:9876");
            verify(client).setVipChannelEnabled(false);
            verify(client).setConsumeThreadMin(2);
            verify(client).setConsumeThreadMax(4);
            verify(client).setConsumeMessageBatchMaxSize(16);
            verify(client).subscribe("short-link-click-stats", "MARKETING");
            verify(client, times(1)).subscribe(anyString(), anyString());
            verify(client).registerMessageListener(consumer);
        }

        var customProps = new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, "10.2.3.4:9876", "custom-click-topic", "custom-click-group", "CUSTOM_TAG", 3, 6, 32, true);
        var customConsumer = new ClickStatsRocketMqConsumer(json, stats, customProps);
        try (var construction = mockConstruction(DefaultMQPushConsumer.class)) {
            var client = customConsumer.createConsumer();
            assertThat(construction.constructed()).containsExactly(client);
            verify(client).setNamesrvAddr("10.2.3.4:9876");
            verify(client).setVipChannelEnabled(true);
            verify(client).setConsumeThreadMin(3);
            verify(client).setConsumeThreadMax(6);
            verify(client).setConsumeMessageBatchMaxSize(32);
            verify(client).subscribe("custom-click-topic", "CUSTOM_TAG");
            verify(client).registerMessageListener(customConsumer);
        }
    }

    @Test
    void managesConsumerLifecycleIdempotentlyAndStopsBeforeRelayAndProducer() throws Exception {
        assertThat(consumer.getPhase()).isEqualTo(ClickStatsRocketMqConsumer.CONSUMER_LIFECYCLE_PHASE);
        assertThat(consumer.getPhase()).isGreaterThan(OutboxRelayScheduler.RELAY_LIFECYCLE_PHASE);
        assertThat(OutboxRelayScheduler.RELAY_LIFECYCLE_PHASE)
                .isGreaterThan(PolicyConfiguration.PRODUCER_LIFECYCLE_PHASE);

        try (var construction = mockConstruction(DefaultMQPushConsumer.class)) {
            consumer.start();
            consumer.start();
            assertThat(consumer.isRunning()).isTrue();
            assertThat(construction.constructed()).hasSize(1);
            DefaultMQPushConsumer pushConsumer = construction.constructed().getFirst();
            verify(pushConsumer, times(1)).start();

            consumer.stop();
            consumer.stop();
            assertThat(consumer.isRunning()).isFalse();
            verify(pushConsumer, times(1)).shutdown();
        }
    }

    @Test
    void validatesConsumerProperties() {
        assertThatThrownBy(() -> new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, " ", "topic", "group", "MARKETING", 2, 4, 16, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, "127.0.0.1:9876", " ", "group", "MARKETING", 2, 4, 16, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, "127.0.0.1:9876", "topic", " ", "MARKETING", 2, 4, 16, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, "127.0.0.1:9876", "topic", "group", " ", 2, 4, 16, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClickStatsRocketMqConsumer.ClickStatsRocketMqProperties(
                true, "127.0.0.1:9876", "topic", "group", "MARKETING", 5, 2, 16, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retriesFirstFailureButAcknowledgesExactlyProcessedPrefix() {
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

    private MessageExt message(String id) {
        var bucket = new ClickStatsBucketItem("AbCd1234", "1", LocalDateTime.now(), "BOT", "CURL", 1);
        var batch = new ClickStatsBatchMessage(id, "default", "MARKETING", Instant.now(), List.of(bucket));
        var message = new MessageExt();
        message.setBody(json.writeValueAsBytes(batch));
        return message;
    }
}
