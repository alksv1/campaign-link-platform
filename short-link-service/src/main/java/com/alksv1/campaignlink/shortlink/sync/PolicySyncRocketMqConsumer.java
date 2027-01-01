package com.alksv1.campaignlink.shortlink.sync;

import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyRequest;
import com.alksv1.campaignlink.common.contract.shortlink.BatchSyncPolicyResponse;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import com.alksv1.campaignlink.shortlink.messaging.JsonMessageCodec;
import com.alksv1.campaignlink.shortlink.messaging.MessageCodecException;
import com.alksv1.campaignlink.shortlink.service.ShortLinkService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@ConditionalOnProperty(
        prefix = "short-link.policy-sync.rocketmq",
        name = "enabled",
        havingValue = "true"
)
public class PolicySyncRocketMqConsumer implements SmartLifecycle, AutoCloseable {

    public static final String CONSUME_METRIC = "short_link.policy_sync.mq.consume";
    public static final String CONSUME_LATENCY_METRIC = "short_link.policy_sync.mq.consume.latency";
    public static final String RESULT_TAG = "result";
    public static final int LIFECYCLE_PHASE = -200;

    private static final Logger log = LoggerFactory.getLogger(PolicySyncRocketMqConsumer.class);

    private final PolicySyncRocketMqProperties properties;
    private final JsonMessageCodec messageCodec;
    private final ShortLinkService shortLinkService;
    private final RocketMqConsumerClient consumerClient;

    private final Counter appliedCounter;
    private final Counter skippedCounter;
    private final Counter retryCounter;
    private final Counter malformedCounter;
    private final Timer consumeLatencyTimer;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PolicySyncRocketMqConsumer(
            PolicySyncRocketMqProperties properties,
            JsonMessageCodec messageCodec,
            ShortLinkService shortLinkService,
            RocketMqConsumerClient consumerClient,
            MeterRegistry meterRegistry
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.messageCodec = Objects.requireNonNull(messageCodec, "messageCodec must not be null");
        this.shortLinkService = Objects.requireNonNull(shortLinkService, "shortLinkService must not be null");
        this.consumerClient = Objects.requireNonNull(consumerClient, "consumerClient must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.appliedCounter = registerConsumeCounter(meterRegistry, "applied");
        this.skippedCounter = registerConsumeCounter(meterRegistry, "skipped");
        this.retryCounter = registerConsumeCounter(meterRegistry, "retry");
        this.malformedCounter = registerConsumeCounter(meterRegistry, "malformed");
        this.consumeLatencyTimer = Timer.builder(CONSUME_LATENCY_METRIC)
                .description("Latency of consuming policy sync events from RocketMQ")
                .register(meterRegistry);
    }

    public ConsumeConcurrentlyStatus consumeMessages(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        if (messages == null || messages.isEmpty()) {
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        }

        for (int index = 0; index < messages.size(); index++) {
            MessageExt message = messages.get(index);
            if (message == null) {
                continue;
            }
            String msgId = message.getMsgId();
            long startNanos = System.nanoTime();

            BizPolicySyncMessage event;
            try {
                event = messageCodec.decode(message.getBody(), BizPolicySyncMessage.class);
            } catch (MessageCodecException codecException) {
                malformedCounter.increment();
                log.warn(
                        "Skipping malformed policy sync poison-pill message: msgId={}, keys={}, topic={}, reconsumeTimes={}",
                        msgId,
                        message.getKeys(),
                        message.getTopic(),
                        message.getReconsumeTimes(),
                        codecException
                );
                continue;
            }

            try {
                BatchSyncPolicyRequest request = new BatchSyncPolicyRequest(
                        event.appId(),
                        event.bizType(),
                        event.bizId(),
                        event.syncVersion(),
                        event.policyStatus(),
                        event.validFrom(),
                        event.validUntil(),
                        event.updateWindow()
                );
                BatchSyncPolicyResponse response = shortLinkService.batchSyncPolicy(request);
                if (response.applied()) {
                    appliedCounter.increment();
                } else {
                    skippedCounter.increment();
                }
                consumeLatencyTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            } catch (IllegalArgumentException invalidArgException) {
                malformedCounter.increment();
                log.warn(
                        "Skipping invalid policy sync event payload: msgId={}, eventId={}",
                        msgId,
                        event.eventId(),
                        invalidArgException
                );
            } catch (RuntimeException exception) {
                retryCounter.increment();
                log.warn(
                        "Transient failure applying policy sync event; requesting RocketMQ reconsume: msgId={}, eventId={}, bizId={}, syncVersion={}, failedIndex={}",
                        msgId,
                        event.eventId(),
                        event.bizId(),
                        event.syncVersion(),
                        index,
                        exception
                );
                if (index > 0 && context != null) {
                    context.setAckIndex(index - 1);
                    return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                }
                return ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
        }

        return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            try {
                consumerClient.start(this::consumeMessages);
                running.set(true);
                log.info(
                        "RocketMQ policy sync consumer started: consumerGroup={}, namesrvAddr={}, topic={}, tag={}",
                        properties.consumerGroup(),
                        properties.namesrvAddr(),
                        properties.topic(),
                        properties.tag()
                );
            } catch (MQClientException exception) {
                throw new IllegalStateException("Failed to start RocketMQ policy sync consumer", exception);
            }
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (!running.getAndSet(false)) {
                return;
            }
            consumerClient.shutdown();
            log.info("RocketMQ policy sync consumer stopped: consumerGroup={}, topic={}", properties.consumerGroup(), properties.topic());
        }
    }

    @Override
    public void close() {
        stop();
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        return LIFECYCLE_PHASE;
    }

    private static Counter registerConsumeCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(CONSUME_METRIC)
                .description("Number of policy sync events consumed from RocketMQ grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
