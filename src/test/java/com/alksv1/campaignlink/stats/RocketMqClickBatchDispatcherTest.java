package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.impl.RocketMqClickBatchDispatcher;
import com.alksv1.campaignlink.stats.support.ClickStatsBatchMessageCodec;
import com.alksv1.campaignlink.stats.support.ClickStatsMessageCodecException;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RocketMqClickBatchDispatcherTest {

    private final ClickStatsBatchMessageCodec codec = new ClickStatsBatchMessageCodec(new ObjectMapper());
    private final StatsRocketMqProperties properties = StatsRocketMqProperties.enabledDefaults();

    @AfterEach
    void clearInterruptStatus() {
        Thread.interrupted();
    }

    @Test
    void dispatchesBatchSuccessfullyAndRecordsMetricsAndMessageMetadata() throws Exception {
        RocketMqProducerClient client = mock(RocketMqProducerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        SendResult sendResult = new SendResult();
        sendResult.setSendStatus(SendStatus.SEND_OK);
        when(client.send(any(Message.class), anyLong())).thenReturn(sendResult);

        RocketMqClickBatchDispatcher dispatcher = new RocketMqClickBatchDispatcher(properties, codec, client, meterRegistry);
        dispatcher.start();

        ClickStatsBatch batch = sampleBatch("batch-ok-001");
        dispatcher.dispatch(batch);

        ArgumentCaptor<Message> messageCaptor = ArgumentCaptor.forClass(Message.class);
        verify(client).send(messageCaptor.capture(), eq(properties.sendTimeout().toMillis()));
        Message sent = messageCaptor.getValue();
        assertThat(sent.getTopic()).isEqualTo(properties.topic());
        assertThat(sent.getTags()).isEqualTo(properties.tag());
        assertThat(sent.getKeys()).isEqualTo("batch-ok-001");
        assertThat(codec.decode(sent.getBody())).isEqualTo(batch);

        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "success").counter().count()).isEqualTo(1.0);
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "failed").counter().count()).isZero();
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_LATENCY_METRIC).timer().count()).isEqualTo(1L);

        dispatcher.close();
    }

    @Test
    void failsAndIncrementsFailureMetricOnNonSendOkStatusesAndClientExceptions() throws Exception {
        RocketMqProducerClient client = mock(RocketMqProducerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        RocketMqClickBatchDispatcher dispatcher = new RocketMqClickBatchDispatcher(properties, codec, client, meterRegistry);
        dispatcher.start();

        SendResult flushTimeout = new SendResult();
        flushTimeout.setSendStatus(SendStatus.FLUSH_DISK_TIMEOUT);
        SendResult slaveUnavailable = new SendResult();
        slaveUnavailable.setSendStatus(SendStatus.SLAVE_NOT_AVAILABLE);

        when(client.send(any(Message.class), anyLong()))
                .thenReturn(flushTimeout)
                .thenReturn(slaveUnavailable)
                .thenReturn(null)
                .thenThrow(new RemotingTimeoutException("broker paused"))
                .thenThrow(new MQClientException(1, "no route"))
                .thenThrow(new MQBrokerException(2, "broker busy"));

        for (int i = 1; i <= 6; i++) {
            ClickStatsBatch batch = sampleBatch("batch-fail-" + i);
            assertThatThrownBy(() -> dispatcher.dispatch(batch))
                    .isInstanceOf(IllegalStateException.class);
        }

        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "success").counter().count()).isZero();
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "failed").counter().count()).isEqualTo(6.0);
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_LATENCY_METRIC).timer().count()).isZero();

        dispatcher.stop();
    }

    @Test
    void restoresInterruptFlagWhenInterruptedDuringSend() throws Exception {
        RocketMqProducerClient client = mock(RocketMqProducerClient.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        when(client.send(any(Message.class), anyLong())).thenThrow(new InterruptedException("send interrupted"));

        RocketMqClickBatchDispatcher dispatcher = new RocketMqClickBatchDispatcher(properties, codec, client, meterRegistry);
        dispatcher.start();

        assertThatThrownBy(() -> dispatcher.dispatch(sampleBatch("batch-intr-001")))
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(InterruptedException.class);

        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "failed").counter().count()).isEqualTo(1.0);

        dispatcher.stop();
    }

    @Test
    void validatesBatchArgumentsStoppedStateCodecErrorAndLifecycleIdempotency() throws Exception {
        RocketMqProducerClient client = mock(RocketMqProducerClient.class);
        ClickStatsBatchMessageCodec failingCodec = mock(ClickStatsBatchMessageCodec.class);
        when(failingCodec.encode(any())).thenThrow(new ClickStatsMessageCodecException("boom"));
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

        RocketMqClickBatchDispatcher dispatcher = new RocketMqClickBatchDispatcher(properties, failingCodec, client, meterRegistry);
        assertThat(dispatcher.getPhase()).isEqualTo(-100);
        assertThat(dispatcher.isRunning()).isFalse();

        assertThatThrownBy(() -> dispatcher.dispatch(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.dispatch(new ClickStatsBatch("empty-1", List.of())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dispatcher.dispatch(sampleBatch("not-started")))
                .isInstanceOf(IllegalStateException.class);

        dispatcher.start();
        dispatcher.start();
        assertThat(dispatcher.isRunning()).isTrue();
        verify(client, times(1)).start();

        assertThatThrownBy(() -> dispatcher.dispatch(sampleBatch("codec-fail")))
                .isInstanceOf(ClickStatsMessageCodecException.class);
        assertThat(meterRegistry.get(RocketMqClickBatchDispatcher.PRODUCE_METRIC)
                .tag(RocketMqClickBatchDispatcher.RESULT_TAG, "failed").counter().count()).isEqualTo(2.0);

        dispatcher.stop();
        dispatcher.stop();
        dispatcher.close();
        assertThat(dispatcher.isRunning()).isFalse();
        verify(client, times(1)).shutdown();

        RocketMqProducerClient failingStartClient = mock(RocketMqProducerClient.class);
        doThrow(new MQClientException(500, "cannot start")).when(failingStartClient).start();
        RocketMqClickBatchDispatcher failingStartDispatcher = new RocketMqClickBatchDispatcher(
                properties, codec, failingStartClient, new SimpleMeterRegistry()
        );
        assertThatThrownBy(failingStartDispatcher::start)
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(MQClientException.class);
        assertThat(failingStartDispatcher.isRunning()).isFalse();
    }

    private static ClickStatsBatch sampleBatch(String batchId) {
        return new ClickStatsBatch(
                batchId,
                List.of(new ClickStatsBucket(
                        1L,
                        10L,
                        "douyin",
                        LocalDateTime.of(2026, 4, 16, 12, 30),
                        "MOBILE",
                        "CHROME",
                        5L
                ))
        );
    }
}
