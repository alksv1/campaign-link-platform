package com.alksv1.campaignlink.shortlink.sync;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import com.alksv1.campaignlink.shortlink.messaging.JsonMessageCodec;
import com.alksv1.campaignlink.shortlink.messaging.MessageCodecException;
import com.alksv1.campaignlink.shortlink.service.ShortLinkService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.heartbeat.MessageModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PolicySyncRocketMqConsumerTest {

    @Test
    void appliesValidEventsSkipsPoisonPillsAndRetriesOnTransientErrors() throws Exception {
        JsonMessageCodec codec = new JsonMessageCodec(JsonMapper.builder().build());
        ShortLinkService shortLinkService = mock(ShortLinkService.class);
        RocketMqConsumerClient consumerClient = mock(RocketMqConsumerClient.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PolicySyncRocketMqProperties props = PolicySyncRocketMqProperties.enabledDefaults();

        BizPolicySyncMessage validEvent = new BizPolicySyncMessage(
                "evt-1", "default", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.BLOCKED,
                null, null, false, Instant.parse("2026-06-15T10:00:00Z")
        );
        BizPolicySyncMessage staleEvent = new BizPolicySyncMessage(
                "evt-2", "default", "MARKETING", "camp-1", 1L, ShortLinkPolicyStatus.NORMAL,
                null, null, false, Instant.parse("2026-06-15T10:00:01Z")
        );

        MessageExt validMsg = messageExt("m1", codec.encode(validEvent));
        MessageExt staleMsg = messageExt("m2", codec.encode(staleEvent));
        MessageExt poisonMsg = messageExt("m3", "{corrupt-json".getBytes(StandardCharsets.UTF_8));

        when(shortLinkService.batchSyncPolicy(any(BatchSyncPolicyRequest.class)))
                .thenReturn(new BatchSyncPolicyResponse(2, true))
                .thenReturn(new BatchSyncPolicyResponse(0, false));

        try (PolicySyncRocketMqConsumer consumer = new PolicySyncRocketMqConsumer(
                props, codec, shortLinkService, consumerClient, registry
        )) {
            assertThat(consumer.getPhase()).isEqualTo(PolicySyncRocketMqConsumer.LIFECYCLE_PHASE);
            consumer.start();
            assertThat(consumer.isRunning()).isTrue();

            // Mixed batch: applied + stale skipped + malformed poison pill skipped -> CONSUME_SUCCESS
            ConsumeConcurrentlyStatus status = consumer.consumeMessages(List.of(validMsg, staleMsg, poisonMsg), null);
            assertThat(status).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);

            // Transient DB error at index 0 -> RECONSUME_LATER
            doThrow(new RuntimeException("db timeout")).when(shortLinkService).batchSyncPolicy(any());
            assertThat(consumer.consumeMessages(List.of(validMsg), null))
                    .isEqualTo(ConsumeConcurrentlyStatus.RECONSUME_LATER);

            // Transient DB error at index 1 -> partial ackIndex=0 + CONSUME_SUCCESS
            doReturn(new BatchSyncPolicyResponse(1, true))
                    .doThrow(new RuntimeException("transient db lock"))
                    .when(shortLinkService).batchSyncPolicy(any());
            ConsumeConcurrentlyContext context = new ConsumeConcurrentlyContext(new MessageQueue());
            assertThat(consumer.consumeMessages(List.of(validMsg, staleMsg), context))
                    .isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
            assertThat(context.getAckIndex()).isZero();

            // Empty list -> CONSUME_SUCCESS
            assertThat(consumer.consumeMessages(List.of(), null)).isEqualTo(ConsumeConcurrentlyStatus.CONSUME_SUCCESS);
        }

        verify(consumerClient).shutdown();
        assertThat(registry.get(PolicySyncRocketMqConsumer.CONSUME_METRIC).tag("result", "applied").counter().count()).isEqualTo(2.0);
        assertThat(registry.get(PolicySyncRocketMqConsumer.CONSUME_METRIC).tag("result", "skipped").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(PolicySyncRocketMqConsumer.CONSUME_METRIC).tag("result", "malformed").counter().count()).isEqualTo(1.0);
        assertThat(registry.get(PolicySyncRocketMqConsumer.CONSUME_METRIC).tag("result", "retry").counter().count()).isEqualTo(2.0);
    }

    @Test
    void configuresDefaultConsumerClientAndValidatesCodecErrors() throws Exception {
        PolicySyncRocketMqProperties props = PolicySyncRocketMqProperties.enabledDefaults();
        DefaultMQPushConsumer mockConsumer = mock(DefaultMQPushConsumer.class);
        MessageListenerConcurrently listener = (msgs, ctx) -> ConsumeConcurrentlyStatus.CONSUME_SUCCESS;

        DefaultRocketMqConsumerClient client = new DefaultRocketMqConsumerClient(props, group -> {
            assertThat(group).isEqualTo("short-link-policy-sync-consumer");
            return mockConsumer;
        });

        client.start(listener);
        client.start(listener);
        verify(mockConsumer).setNamesrvAddr("127.0.0.1:9876");
        verify(mockConsumer).setMessageModel(MessageModel.CLUSTERING);
        verify(mockConsumer).setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        verify(mockConsumer).subscribe("short-link-policy-sync", "*");
        verify(mockConsumer).registerMessageListener(listener);
        verify(mockConsumer, times(1)).start();

        client.shutdown();
        client.shutdown();
        verify(mockConsumer, times(1)).shutdown();
        assertThat(new PolicySyncConfig().rocketMqConsumerClient(props)).isInstanceOf(DefaultRocketMqConsumerClient.class);

        JsonMessageCodec codec = new JsonMessageCodec(JsonMapper.builder().build());
        assertThatThrownBy(() -> codec.encode(null)).isInstanceOf(MessageCodecException.class);
        assertThatThrownBy(() -> codec.decode(new byte[0], BizPolicySyncMessage.class)).isInstanceOf(MessageCodecException.class);
        assertThatThrownBy(() -> codec.decode("null".getBytes(StandardCharsets.UTF_8), BizPolicySyncMessage.class))
                .isInstanceOf(MessageCodecException.class);
    }

    private static MessageExt messageExt(String msgId, byte[] body) {
        MessageExt ext = new MessageExt();
        ext.setMsgId(msgId);
        ext.setTopic("short-link-policy-sync");
        ext.setBody(body);
        return ext;
    }
}
