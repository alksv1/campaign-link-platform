package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import com.alksv1.campaignlink.stats.model.BatchPersistResult;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.stats.support.ClickStatsBatchMessageCodec;
import com.alksv1.campaignlink.stats.support.ClickStatsMessageCodecException;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerClient;
import com.alksv1.campaignlink.stats.support.RocketMqConsumerEnabledCondition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Apache RocketMQ 的异步点击统计幂等消费者。
 *
 * <p>生命周期阶段为 {@value #LIFECYCLE_PHASE}：早于生产者（phase -100）启动，晚于生产者停止、
 * 早于 {@code DisposableBean} 关闭 HikariCP 连接池前停止，确保在途批次平稳落库。
 * 消费端采取 At-Least-Once + {@code click_batch_dedup} 幂等去重语义：
 * <ul>
 *   <li>反序列化损坏或业务不变式非法的毒丸消息直接记录指标并跳过，避免无限重试阻塞队列；</li>
 *   <li>持久化阶段发生瞬态数据库异常时：若首条消息失败（{@code index == 0}）或上下文为空，返回
 *       {@link ConsumeConcurrentlyStatus#RECONSUME_LATER} 触发整批退避重投；若批次中间失败（{@code index > 0}），
 *       遵循 RocketMQ 协议设置 {@code context.setAckIndex(index - 1)} 并返回
 *       {@link ConsumeConcurrentlyStatus#CONSUME_SUCCESS}，使已落库的 {@code [0..index-1]} 完成 ACK、
 *       仅将 {@code [index..size-1]} 退回 Broker 重投，配合 {@link ClickStatsBatchService} 幂等去重保障零重复累加。</li>
 * </ul></p>
 */
@Service
@Conditional(RocketMqConsumerEnabledCondition.class)
public class ClickStatsRocketMqConsumer implements SmartLifecycle, AutoCloseable {

    public static final String CONSUME_METRIC = "campaignlink.stats.mq.consume";
    public static final String CONSUME_LATENCY_METRIC = "campaignlink.stats.mq.consume.latency";
    public static final String RESULT_TAG = "result";
    public static final int LIFECYCLE_PHASE = -200;

    private static final Logger log = LoggerFactory.getLogger(ClickStatsRocketMqConsumer.class);

    private final StatsRocketMqProperties properties;
    private final ClickStatsBatchMessageCodec messageCodec;
    private final ClickStatsBatchService clickStatsBatchService;
    private final RocketMqConsumerClient consumerClient;

    private final Counter appliedCounter;
    private final Counter duplicateCounter;
    private final Counter emptyCounter;
    private final Counter retryCounter;
    private final Counter malformedCounter;
    private final Timer consumeLatencyTimer;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public ClickStatsRocketMqConsumer(
            StatsRocketMqProperties properties,
            ClickStatsBatchMessageCodec messageCodec,
            ClickStatsBatchService clickStatsBatchService,
            RocketMqConsumerClient consumerClient,
            MeterRegistry meterRegistry
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.messageCodec = Objects.requireNonNull(messageCodec, "messageCodec must not be null");
        this.clickStatsBatchService = Objects.requireNonNull(clickStatsBatchService, "clickStatsBatchService must not be null");
        this.consumerClient = Objects.requireNonNull(consumerClient, "consumerClient must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.appliedCounter = registerConsumeCounter(meterRegistry, "applied");
        this.duplicateCounter = registerConsumeCounter(meterRegistry, "duplicate");
        this.emptyCounter = registerConsumeCounter(meterRegistry, "empty");
        this.retryCounter = registerConsumeCounter(meterRegistry, "retry");
        this.malformedCounter = registerConsumeCounter(meterRegistry, "malformed");
        this.consumeLatencyTimer = Timer.builder(CONSUME_LATENCY_METRIC)
                .description("Latency of consuming and persisting click stats batches from RocketMQ")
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
            String keys = message.getKeys();
            long startNanos = System.nanoTime();

            ClickStatsBatch batch;
            try {
                batch = messageCodec.decode(message.getBody());
            } catch (ClickStatsMessageCodecException codecException) {
                malformedCounter.increment();
                log.warn(
                        "忽略无法反序列化的点击统计 RocketMQ 毒丸消息: msgId={}, keys={}, topic={}, reconsumeTimes={}",
                        msgId,
                        keys,
                        message.getTopic(),
                        message.getReconsumeTimes(),
                        codecException
                );
                continue;
            }

            try {
                BatchPersistResult result = clickStatsBatchService.persistBatch(batch);
                switch (result) {
                    case APPLIED -> appliedCounter.increment();
                    case DUPLICATE_SKIPPED -> duplicateCounter.increment();
                    case EMPTY_SKIPPED -> emptyCounter.increment();
                }
                consumeLatencyTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
            } catch (RuntimeException exception) {
                retryCounter.increment();
                log.warn(
                        "消费点击统计批次落库失败，将由 RocketMQ 从失败位置重试投递: msgId={}, batchId={}, failedIndex={}, reconsumeTimes={}",
                        msgId,
                        batch.batchId(),
                        index,
                        message.getReconsumeTimes(),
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
                        "RocketMQ 点击统计消费者已启动: consumerGroup={}, namesrvAddr={}, topic={}, tag={}, threads=[{}, {}], batchMaxSize={}",
                        properties.consumerGroup(),
                        properties.namesrvAddr(),
                        properties.topic(),
                        properties.tag(),
                        properties.consumeThreadMin(),
                        properties.consumeThreadMax(),
                        properties.consumeBatchMaxSize()
                );
            } catch (MQClientException exception) {
                throw new IllegalStateException("Failed to start RocketMQ click stats consumer", exception);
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
            log.info(
                    "RocketMQ 点击统计消费者已关闭: consumerGroup={}, topic={}",
                    properties.consumerGroup(),
                    properties.topic()
            );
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
                .description("Number of click stats batches consumed from RocketMQ grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
