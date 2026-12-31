package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.service.impl.ClickStatsRocketMqConsumer;
import com.alksv1.campaignlink.stats.support.ClickStatsBatchMessageCodec;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClickStatsRocketMqConsumerTest {

    private final ClickStatsBatchMessageCodec codec = new ClickStatsBatchMessageCodec(new ObjectMapper());
    private final StatsRocketMqProperties properties = StatsRocketMqProperties.enabledDefaults();

    @Test
    void consumesAppliedDuplicateAndEmptyBatchesAndRecordsMetrics() {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        RocketMqConsumerClient client = mock(RocketMqConsumerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        ClickStatsBatch appliedBatch = sampleBatch("batch-applied");
        ClickStatsBatch duplicateBatch = sampleBatch("batch-duplicate");
        ClickStatsBatch emptyBatch = new ClickStatsBatch("batch-empty", List.of());

        when(batchService.persistBatch(appliedBatch)).thenReturn(BatchPersistResult.APPLIED);
        when(batchService.persistBatch(duplicateBatch)).thenReturn(BatchPersistResult.DUPLICATE_SKIPPED);
        when(batchService.persistBatch(emptyBatch)).thenReturn(BatchPersistResult.EMPTY_SKIPPED);

        ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, client, meterRegistry
        );

        assertThat(consumer.consumeMessages(List.of(toMessage("m1", appliedBatch)), mock(ConsumeConcurrentlyContext.class)))
                .isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(consumer.consumeMessages(List.of(toMessage("m2", duplicateBatch)), mock(ConsumeConcurrentlyContext.class)))
                .isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(consumer.consumeMessages(List.of(toMessage("m3", emptyBatch)), mock(ConsumeConcurrentlyContext.class)))
                .isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);

        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "applied").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "duplicate").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "empty").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "retry").counter().count()).isZero();
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "malformed").counter().count()).isZero();
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_LATENCY_METRIC).timer().count()).isEqualTo(3L);
    }

    @Test
    void skipsCorruptPoisonPillWithoutRetryingOrCallingBatchService() {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        RocketMqConsumerClient client = mock(RocketMqConsumerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, client, meterRegistry
        );

        MessageExt poison = new MessageExt();
        poison.setMsgId("poison-1");
        poison.setKeys("corrupt-key");
        poison.setTopic(properties.topic());
        poison.setBody("{broken-json".getBytes(StandardCharsets.UTF_8));

        ConsumeConcurrentlyStatus status = consumer.consumeMessages(List.of(poison), mock(ConsumeConcurrentlyContext.class));

        assertThat(status).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        verify(batchService, never()).persistBatch(any());
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "malformed").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_LATENCY_METRIC).timer().count()).isZero();
    }

    @Test
    void acknowledgesOnlyTheCompletedPrefixAndStopsAtTheFirstPersistenceFailure() {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        RocketMqConsumerClient client = mock(RocketMqConsumerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        ClickStatsBatch okBatch = sampleBatch("batch-ok-mixed");
        ClickStatsBatch duplicateBatch = sampleBatch("batch-duplicate");
        ClickStatsBatch failingBatch = sampleBatch("batch-db-down");
        ClickStatsBatch pendingBatch = sampleBatch("batch-pending");

        when(batchService.persistBatch(okBatch)).thenReturn(BatchPersistResult.APPLIED);
        when(batchService.persistBatch(duplicateBatch)).thenReturn(BatchPersistResult.DUPLICATE_SKIPPED);
        when(batchService.persistBatch(failingBatch)).thenThrow(new RuntimeException("MySQL connection refused"));

        ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, client, meterRegistry
        );

        MessageExt okMsg = toMessage("msg-ok", okBatch);
        MessageExt badMsg = toMessage("msg-fail", failingBatch);
        badMsg.setReconsumeTimes(2);

        ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());
        ConsumeConcurrentlyStatus status = consumer.consumeMessages(
                List.of(okMsg, toMessage("msg-duplicate", duplicateBatch), badMsg, toMessage("msg-pending", pendingBatch)),
                context
        );

        assertThat(status).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(context.getAckIndex()).isEqualTo(1);
        verify(batchService).persistBatch(okBatch);
        verify(batchService).persistBatch(duplicateBatch);
        verify(batchService).persistBatch(failingBatch);
        verify(batchService, never()).persistBatch(pendingBatch);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "applied").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(ClickStatsRocketMqConsumer.CONSUME_METRIC)
                .tag(ClickStatsRocketMqConsumer.RESULT_TAG, "retry").counter().count()).isEqualTo(1.0);

        // Empty / null list returns CONSUME_SUCCESS safely
        assertThat(consumer.consumeMessages(null, null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        assertThat(consumer.consumeMessages(List.of(), null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
    }

    @Test
    void retriesTheEntireBatchWhenTheFirstMessageFails() {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        ClickStatsBatch failing = sampleBatch("first-failure");
        ClickStatsBatch pending = sampleBatch("pending");
        when(batchService.persistBatch(failing)).thenThrow(new RuntimeException("MySQL unavailable"));
        ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, mock(RocketMqConsumerClient.class), new SimpleMeterRegistry()
        );
        ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());

        ConsumeConcurrentlyStatus status = consumer.consumeMessages(
                List.of(toMessage("m1", failing), toMessage("m2", pending)), context
        );

        assertThat(status).isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);
        assertThat(context.getAckIndex()).isEqualTo(-1);
        verify(batchService, never()).persistBatch(pending);
    }

    @Test
    void managesSmartLifecycleIdempotentlyAndRegistersListenerAtPhaseMinus200() throws Exception {
        ClickStatsBatchService batchService = mock(ClickStatsBatchService.class);
        RocketMqConsumerClient client = mock(RocketMqConsumerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        ClickStatsBatch batch = sampleBatch("batch-listener");
        when(batchService.persistBatch(batch)).thenReturn(BatchPersistResult.APPLIED);

        ClickStatsRocketMqConsumer consumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, client, meterRegistry
        );

        assertThat(consumer.getPhase()).isEqualTo(-200);
        assertThat(consumer.isRunning()).isFalse();

        consumer.start();
        consumer.start();
        assertThat(consumer.isRunning()).isTrue();

        ArgumentCaptor<MessageListenerConcurrently> listenerCaptor = ArgumentCaptor.forClass(MessageListenerConcurrently.class);
        verify(client, times(1)).start(listenerCaptor.capture());

        ConsumeConcurrentlyStatus status = listenerCaptor.getValue()
                .consumeMessage(List.of(toMessage("m-listener", batch)), mock(ConsumeConcurrentlyContext.class));
        assertThat(status).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);

        consumer.stop();
        consumer.stop();
        consumer.close();
        assertThat(consumer.isRunning()).isFalse();
        verify(client, times(1)).shutdown();

        RocketMqConsumerClient failingClient = mock(RocketMqConsumerClient.class);
        doThrow(new MQClientException(500, "consumer start failed")).when(failingClient).start(any());
        ClickStatsRocketMqConsumer failingConsumer = new ClickStatsRocketMqConsumer(
                properties, codec, batchService, failingClient, new SimpleMeterRegistry()
        );
        assertThatThrownBy(failingConsumer::start)
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(MQClientException.class);
        assertThat(failingConsumer.isRunning()).isFalse();
    }

    private MessageExt toMessage(String msgId, ClickStatsBatch batch) {
        MessageExt msg = new MessageExt();
        msg.setMsgId(msgId);
        msg.setTopic(properties.topic());
        msg.setTags(properties.tag());
        msg.setKeys(batch.batchId());
        msg.setBody(codec.encode(batch));
        return msg;
    }

    private static ClickStatsBatch sampleBatch(String batchId) {
        return new ClickStatsBatch(
                batchId,
                List.of(new ClickStatsBucket(
                        1L,
                        10L,
                        "wechat",
                        LocalDateTime.of(2026, 4, 16, 12, 30),
                        "DESKTOP",
                        "CHROME",
                        9L
                ))
        );
    }
}
