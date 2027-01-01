package com.alksv1.campaignlink.campaign.stats;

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
import static org.mockito.Mockito.*;

class ClickStatsRocketMqConsumerTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ClickStatsService stats = mock(ClickStatsService.class);
    private final ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(json, stats);
    private final ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());

    @Test
    void subscribesOnlyToMarketingClicks() throws Exception {
        try (var construction = mockConstruction(DefaultMQPushConsumer.class)) {
            var client = consumer.clickConsumer("127.0.0.1:9876");
            assertThat(construction.constructed()).containsExactly(client);
            verify(client).subscribe("short-link-click-stats", "MARKETING");
            verify(client, times(1)).subscribe(anyString(), anyString());
        }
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
