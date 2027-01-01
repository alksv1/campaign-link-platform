package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.stats.ClickStatsRocketMqConsumer;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PolicyConfigurationTest {
    @Test
    void policyExecutorBoundsMaxPoolSizeAndQueueCapacity() {
        var config = new PolicyConfiguration();
        var defaultExecutor = config.policyExecutor(PolicySyncProperties.defaults());
        defaultExecutor.initialize();
        try {
            assertThat(defaultExecutor.getCorePoolSize()).isEqualTo(2);
            assertThat(defaultExecutor.getMaxPoolSize()).isEqualTo(4);
            assertThat(defaultExecutor.getQueueCapacity()).isEqualTo(256);
        } finally {
            defaultExecutor.shutdown();
        }

        var custom = new PolicySyncProperties("http",
                new PolicySyncProperties.Executor(3, 6, 128, 7),
                PolicySyncProperties.RocketMq.defaults());
        var executor = config.policyExecutor(custom);
        executor.initialize();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(3);
            assertThat(executor.getMaxPoolSize()).isEqualTo(6);
            assertThat(executor.getQueueCapacity()).isEqualTo(128);
            assertThat(executor.getThreadNamePrefix()).isEqualTo("policy-relay-");
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void rocketPublisherUsesConfiguredPropertiesAndLifecycleOrdering() throws Exception {
        var producer = mock(DefaultMQProducer.class);
        var result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        when(producer.send(any(Message.class), eq(1500L))).thenReturn(result);

        var group = new AtomicReference<String>();
        var rocketConfig = new PolicySyncProperties.RocketMq(
                "mq-host:9876",
                "custom-policy-topic",
                "custom-policy-group",
                Duration.ofMillis(1500),
                2,
                true
        );
        var publisher = new PolicyConfiguration.RocketMqPolicyPublisher(
                rocketConfig,
                JsonMapper.builder().build(),
                producerGroup -> {
                    group.set(producerGroup);
                    return producer;
                }
        );
        var message = new BizPolicySyncMessage("key", "default", "MARKETING", "1", 1L,
                ShortLinkPolicyStatus.BLOCKED, null, null, true, Instant.now());

        assertThat(publisher.isRunning()).isFalse();
        assertThat(publisher.getPhase()).isEqualTo(PolicyConfiguration.PRODUCER_LIFECYCLE_PHASE);
        assertThat(publisher.getPhase()).isLessThan(ClickStatsRocketMqConsumer.LIFECYCLE_PHASE);
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);

        publisher.start();
        publisher.start();
        assertThat(publisher.isRunning()).isTrue();
        assertThat(group.get()).isEqualTo("custom-policy-group");
        verify(producer, times(1)).start();
        verify(producer).setNamesrvAddr("mq-host:9876");
        verify(producer).setSendMsgTimeout(1500);
        verify(producer).setRetryTimesWhenSendFailed(2);
        verify(producer).setRetryTimesWhenSendAsyncFailed(2);
        verify(producer).setVipChannelEnabled(true);

        publisher.publish(message);
        verify(producer).send(argThat((Message m) -> m.getTopic().equals("custom-policy-topic")
                && m.getTags().equals("MARKETING")
                && m.getKeys().equals("key")), eq(1500L));

        result.setSendStatus(SendStatus.FLUSH_DISK_TIMEOUT);
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);

        publisher.stop();
        publisher.stop();
        assertThat(publisher.isRunning()).isFalse();
        verify(producer, times(1)).shutdown();
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void validatesPolicySyncProperties() {
        assertThatThrownBy(() -> new PolicySyncProperties.Executor(0, 4, 10, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.Executor(4, 2, 10, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.Executor(2, 4, -1, 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.Executor(2, 4, 10, -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.RocketMq("a:1", " ", "g", Duration.ofSeconds(1), 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.RocketMq("a:1", "t", " ", Duration.ofSeconds(1), 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.RocketMq("a:1", "t", "g", Duration.ZERO, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicySyncProperties.RocketMq("a:1", "t", "g", Duration.ofSeconds(1), -1, false))
                .isInstanceOf(IllegalArgumentException.class);

        var blankNamesrv = new PolicySyncProperties.RocketMq(" ", "t", "g", Duration.ofSeconds(1), 0, false);
        assertThat(new PolicySyncProperties("http", PolicySyncProperties.Executor.defaults(), blankNamesrv).mode())
                .isEqualTo("http");
        assertThatThrownBy(() -> new PolicySyncProperties("rocketmq", PolicySyncProperties.Executor.defaults(), blankNamesrv))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
