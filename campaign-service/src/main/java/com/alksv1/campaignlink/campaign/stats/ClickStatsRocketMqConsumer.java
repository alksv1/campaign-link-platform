package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Objects;

import static org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.*;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "campaign.stats.rocketmq.enabled", havingValue = "true")
public class ClickStatsRocketMqConsumer implements MessageListenerConcurrently {
    private static final Logger log = LoggerFactory.getLogger(ClickStatsRocketMqConsumer.class);
    private final ObjectMapper json;
    private final ClickStatsService stats;

    public ClickStatsRocketMqConsumer(ObjectMapper json, ClickStatsService stats) {
        this.json = json;
        this.stats = stats;
    }

    @Bean(initMethod = "start", destroyMethod = "shutdown")
    DefaultMQPushConsumer clickConsumer(@Value("${campaign.namesrv}") String namesrv) throws MQClientException {
        var consumer = new DefaultMQPushConsumer("campaign-click-stats-consumer");
        consumer.setNamesrvAddr(namesrv);
        consumer.setVipChannelEnabled(false);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeThreadMin(2);
        consumer.setConsumeThreadMax(4);
        consumer.setConsumeMessageBatchMaxSize(16);
        consumer.subscribe("short-link-click-stats", "MARKETING");
        consumer.registerMessageListener(this);
        return consumer;
    }

    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        for (int index = 0; index < messages.size(); index++) {
            MessageExt message = messages.get(index);
            ClickStatsBatchMessage batch;
            try {
                batch = Objects.requireNonNull(json.readValue(message.getBody(), ClickStatsBatchMessage.class));
            } catch (RuntimeException malformed) {
                log.warn("Skipping malformed click batch at index {}", index, malformed);
                continue;
            }
            try {
                stats.consume(batch);
            } catch (RuntimeException transientFailure) {
                log.warn("Retrying click batch {}", batch.batchId(), transientFailure);
                if (index > 0 && context != null) {
                    context.setAckIndex(index - 1);
                    return CONSUME_SUCCESS;
                }
                return RECONSUME_LATER;
            }
        }
        return CONSUME_SUCCESS;
    }
}
