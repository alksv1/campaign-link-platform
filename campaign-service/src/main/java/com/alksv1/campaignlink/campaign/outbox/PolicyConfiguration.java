package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.link.ShortLinkInternalClient;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class PolicyConfiguration {
    @Bean
    ThreadPoolTaskExecutor policyExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("policy-relay-");
        executor.setCorePoolSize(2);
        executor.setQueueCapacity(256);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(5);
        return executor;
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "http")
    PolicyPublisher httpPublisher(ShortLinkInternalClient client) {
        return message -> client.sync(new BatchSyncPolicyRequest(message.appId(), message.bizType(), message.bizId(),
                message.syncVersion(), message.policyStatus(), message.validFrom(), message.validUntil(),
                message.updateWindow()));
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    DefaultMQProducer producer(@Value("${campaign.namesrv}") String namesrv) {
        var producer = new DefaultMQProducer("campaign-policy-producer");
        producer.setNamesrvAddr(namesrv);
        producer.setVipChannelEnabled(false);
        producer.setRetryTimesWhenSendFailed(0);
        return producer;
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.policy-sync.mode", havingValue = "rocketmq")
    PolicyPublisher rocketPublisher(DefaultMQProducer producer, ObjectMapper json) {
        return event -> {
            var message = new Message("short-link-policy-sync", event.bizType(), event.eventId(),
                    json.writeValueAsBytes(event));
            var result = producer.send(message, 2000);
            if (result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("Policy send failed: " + result.getSendStatus());
            }
        };
    }
}
