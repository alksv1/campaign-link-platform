package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyConfigurationTest {
    @Test
    void synchronousSendRequiresBrokerSuccess() throws Exception {
        var config = new PolicyConfiguration();
        var producer = mock(DefaultMQProducer.class);
        var result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        when(producer.send(any(Message.class), eq(2000L))).thenReturn(result);
        var publisher = config.rocketPublisher(producer, JsonMapper.builder().build());
        var message = new BizPolicySyncMessage("key", "default", "MARKETING", "1", 1L,
                ShortLinkPolicyStatus.BLOCKED, null, null, true, Instant.now());
        publisher.publish(message);
        verify(producer).send(argThat((Message m) -> m.getTopic().equals("short-link-policy-sync")
                && m.getKeys().equals("key")), eq(2000L));
        result.setSendStatus(SendStatus.FLUSH_DISK_TIMEOUT);
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);
    }
}
