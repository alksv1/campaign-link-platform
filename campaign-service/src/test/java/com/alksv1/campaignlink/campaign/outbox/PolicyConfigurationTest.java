package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.link.ShortLinkInternalClient;
import com.alksv1.campaignlink.campaign.stats.ClickStatsRocketMqConsumer;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyConfigurationTest {
    @Test
    void policyExecutorHasBoundedPoolAndQueue() {
        var config = new PolicyConfiguration();
        ThreadPoolTaskExecutor executor = config.policyExecutor();
        assertThat(executor.getCorePoolSize()).isEqualTo(2);
        assertThat(executor.getMaxPoolSize()).isEqualTo(4);
        assertThat(executor.getQueueCapacity()).isEqualTo(256);
    }

    @Test
    void synchronousSendUsesExternalizedPropertiesAndRequiresBrokerSuccess() throws Exception {
        var config = new PolicyConfiguration();
        var props = new PolicyConfiguration.PolicySyncRocketMqProperties(
                "10.0.0.9:9876",
                "custom-policy-topic",
                "custom-policy-group",
                3500L,
                1,
                true
        );
        var producer = mock(DefaultMQProducer.class);
        var result = new SendResult();
        result.setSendStatus(SendStatus.SEND_OK);
        when(producer.send(any(Message.class), eq(3500L))).thenReturn(result);

        var publisher = config.rocketPublisher(producer, JsonMapper.builder().build(), props);
        var message = new BizPolicySyncMessage("key", "default", "MARKETING", "1", 1L,
                ShortLinkPolicyStatus.BLOCKED, null, null, true, Instant.now());
        publisher.publish(message);

        verify(producer).send(argThat((Message m) -> m.getTopic().equals("custom-policy-topic")
                && m.getTags().equals("MARKETING")
                && m.getKeys().equals("key")), eq(3500L));

        result.setSendStatus(SendStatus.FLUSH_DISK_TIMEOUT);
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);

        when(producer.send(any(Message.class), eq(3500L))).thenReturn(null);
        assertThatThrownBy(() -> publisher.publish(message)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void producerConfigurationAndLifecycleOrderShutdownAfterRelayAndConsumer() throws Exception {
        var config = new PolicyConfiguration();
        var props = new PolicyConfiguration.PolicySyncRocketMqProperties(
                "10.0.0.9:9876",
                "custom-policy-topic",
                "custom-policy-group",
                2500L,
                2,
                false
        );

        DefaultMQProducer configured = config.producer(props);
        assertThat(configured.getProducerGroup()).isEqualTo("custom-policy-group");
        assertThat(configured.getNamesrvAddr()).isEqualTo("10.0.0.9:9876");
        assertThat(configured.getSendMsgTimeout()).isEqualTo(2500);
        assertThat(configured.getRetryTimesWhenSendFailed()).isEqualTo(2);
        assertThat(configured.isVipChannelEnabled()).isFalse();

        DefaultMQProducer mockProducer = mock(DefaultMQProducer.class);
        try (var lifecycle = config.policyProducerLifecycle(mockProducer, props)) {
            assertThat(lifecycle.getPhase()).isEqualTo(PolicyConfiguration.PRODUCER_LIFECYCLE_PHASE);
            assertThat(lifecycle.getPhase()).isLessThan(OutboxRelayScheduler.RELAY_LIFECYCLE_PHASE);
            assertThat(OutboxRelayScheduler.RELAY_LIFECYCLE_PHASE)
                    .isLessThan(ClickStatsRocketMqConsumer.CONSUMER_LIFECYCLE_PHASE);

            lifecycle.start();
            lifecycle.start();
            assertThat(lifecycle.isRunning()).isTrue();
            verify(mockProducer, times(1)).start();
        }
        verify(mockProducer, times(1)).shutdown();
    }

    @Test
    void bindsAndValidatesPolicyRocketMqProperties() {
        assertThatThrownBy(() -> new PolicyConfiguration.PolicySyncRocketMqProperties(
                " ", "topic", "group", 2000L, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicyConfiguration.PolicySyncRocketMqProperties(
                "127.0.0.1:9876", " ", "group", 2000L, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicyConfiguration.PolicySyncRocketMqProperties(
                "127.0.0.1:9876", "topic", " ", 2000L, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicyConfiguration.PolicySyncRocketMqProperties(
                "127.0.0.1:9876", "topic", "group", 0L, 0, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PolicyConfiguration.PolicySyncRocketMqProperties(
                "127.0.0.1:9876", "topic", "group", 2000L, -1, false))
                .isInstanceOf(IllegalArgumentException.class);

        new ApplicationContextRunner()
                .withUserConfiguration(PolicyConfiguration.class)
                .withBean(ShortLinkInternalClient.class, () -> mock(ShortLinkInternalClient.class))
                .withPropertyValues(
                        "campaign.policy-sync.mode=http",
                        "campaign.policy-sync.rocketmq.namesrv-addr=10.1.2.3:9876",
                        "campaign.policy-sync.rocketmq.topic=bound-policy-topic",
                        "campaign.policy-sync.rocketmq.producer-group=bound-policy-group",
                        "campaign.policy-sync.rocketmq.send-timeout-ms=4200"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(PolicyConfiguration.PolicySyncRocketMqProperties.class);
                    var bound = context.getBean(PolicyConfiguration.PolicySyncRocketMqProperties.class);
                    assertThat(bound.namesrvAddr()).isEqualTo("10.1.2.3:9876");
                    assertThat(bound.topic()).isEqualTo("bound-policy-topic");
                    assertThat(bound.producerGroup()).isEqualTo("bound-policy-group");
                    assertThat(bound.sendTimeoutMs()).isEqualTo(4200L);
                    var executor = context.getBean("policyExecutor", ThreadPoolTaskExecutor.class);
                    assertThat(executor.getMaxPoolSize()).isEqualTo(4);
                });
    }
}
