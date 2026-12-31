package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.stats.config.StatsRocketMqProperties;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.service.ClickBatchDispatcher;
import com.alksv1.campaignlink.stats.support.ClickStatsBatchMessageCodec;
import com.alksv1.campaignlink.stats.support.RocketMqProducerClient;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Apache RocketMQ 的异步点击统计批次分发器实现。
 *
 * <p>生命周期阶段为 {@value #LIFECYCLE_PHASE}：早于 {@link AsyncAggregatingClickEventRecorder}（phase 0）启动，
 * 晚于聚合器停机排空后再关闭底层 Producer，确保优雅停机尾批可靠发出。同步发送仅运行在后台聚合线程
 * {@code click-stats-aggregator} 上，永不阻塞 HTTP 302 跳转线程；Broker 异常时快速超时失败并向上抛出
 * {@link RuntimeException}，驱动 {@link com.alksv1.campaignlink.stats.support.StatsDegradationController}
 * 进入故障熔断与自动恢复闭环。</p>
 */
@Service
@ConditionalOnProperty(
        prefix = "campaign-link.stats.rocketmq",
        name = "enabled",
        havingValue = "true"
)
public class RocketMqClickBatchDispatcher implements ClickBatchDispatcher, SmartLifecycle, AutoCloseable {

    public static final String PRODUCE_METRIC = "campaignlink.stats.mq.produce";
    public static final String PRODUCE_LATENCY_METRIC = "campaignlink.stats.mq.produce.latency";
    public static final String RESULT_TAG = "result";
    public static final int LIFECYCLE_PHASE = -100;

    private static final Logger log = LoggerFactory.getLogger(RocketMqClickBatchDispatcher.class);

    private final StatsRocketMqProperties properties;
    private final ClickStatsBatchMessageCodec messageCodec;
    private final RocketMqProducerClient producerClient;
    private final Counter produceSuccessCounter;
    private final Counter produceFailedCounter;
    private final Timer produceLatencyTimer;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public RocketMqClickBatchDispatcher(
            StatsRocketMqProperties properties,
            ClickStatsBatchMessageCodec messageCodec,
            RocketMqProducerClient producerClient,
            MeterRegistry meterRegistry
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.messageCodec = Objects.requireNonNull(messageCodec, "messageCodec must not be null");
        this.producerClient = Objects.requireNonNull(producerClient, "producerClient must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");

        this.produceSuccessCounter = Counter.builder(PRODUCE_METRIC)
                .description("Number of click stats batches produced to RocketMQ grouped by result")
                .tag(RESULT_TAG, "success")
                .register(meterRegistry);
        this.produceFailedCounter = Counter.builder(PRODUCE_METRIC)
                .description("Number of click stats batches produced to RocketMQ grouped by result")
                .tag(RESULT_TAG, "failed")
                .register(meterRegistry);
        this.produceLatencyTimer = Timer.builder(PRODUCE_LATENCY_METRIC)
                .description("Latency of producing click stats batches to RocketMQ")
                .register(meterRegistry);
    }

    @Override
    public void dispatch(ClickStatsBatch batch) {
        if (batch == null) {
            throw new IllegalArgumentException("batch must not be null");
        }
        if (batch.buckets().isEmpty()) {
            throw new IllegalArgumentException("batch buckets must not be empty");
        }
        if (!running.get()) {
            produceFailedCounter.increment();
            throw new IllegalStateException("RocketMQ click stats producer is not running");
        }

        byte[] payload;
        try {
            payload = messageCodec.encode(batch);
        } catch (RuntimeException exception) {
            produceFailedCounter.increment();
            log.warn(
                    "序列化点击统计批次失败，放弃发送到 RocketMQ: batchId={}, bucketCount={}",
                    batch.batchId(),
                    batch.buckets().size(),
                    exception
            );
            throw exception;
        }

        Message message = new Message(properties.topic(), properties.tag(), batch.batchId(), payload);
        long sendTimeoutMillis = Math.max(1L, properties.sendTimeout().toMillis());
        long startNanos = System.nanoTime();
        SendResult sendResult;
        try {
            sendResult = producerClient.send(message, sendTimeoutMillis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            produceFailedCounter.increment();
            log.warn(
                    "发送点击统计批次到 RocketMQ 被中断: batchId={}, topic={}, tag={}",
                    batch.batchId(),
                    properties.topic(),
                    properties.tag(),
                    interruptedException
            );
            throw new IllegalStateException(
                    "Interrupted while sending click stats batch " + batch.batchId() + " to RocketMQ",
                    interruptedException
            );
        } catch (MQClientException | RemotingException | MQBrokerException | RuntimeException exception) {
            produceFailedCounter.increment();
            log.warn(
                    "发送点击统计批次到 RocketMQ 失败: batchId={}, topic={}, tag={}, timeoutMs={}",
                    batch.batchId(),
                    properties.topic(),
                    properties.tag(),
                    sendTimeoutMillis,
                    exception
            );
            throw new IllegalStateException(
                    "Failed to send click stats batch " + batch.batchId() + " to RocketMQ",
                    exception
            );
        }

        if (sendResult == null || sendResult.getSendStatus() != SendStatus.SEND_OK) {
            SendStatus status = sendResult == null ? null : sendResult.getSendStatus();
            produceFailedCounter.increment();
            log.warn(
                    "RocketMQ 发送点击统计批次返回非 SEND_OK 状态: batchId={}, topic={}, tag={}, status={}",
                    batch.batchId(),
                    properties.topic(),
                    properties.tag(),
                    status
            );
            throw new IllegalStateException(
                    "RocketMQ send did not succeed for click stats batch " + batch.batchId() + ": status=" + status
            );
        }

        produceSuccessCounter.increment();
        produceLatencyTimer.record(System.nanoTime() - startNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            if (running.get()) {
                return;
            }
            try {
                producerClient.start();
                running.set(true);
                log.info(
                        "RocketMQ 点击统计生产者已启动: producerGroup={}, namesrvAddr={}, topic={}, tag={}, sendTimeoutMs={}, retryTimes={}",
                        properties.producerGroup(),
                        properties.namesrvAddr(),
                        properties.topic(),
                        properties.tag(),
                        properties.sendTimeout().toMillis(),
                        properties.retryTimesWhenSendFailed()
                );
            } catch (MQClientException exception) {
                throw new IllegalStateException("Failed to start RocketMQ click stats producer", exception);
            }
        }
    }

    @Override
    public void stop() {
        synchronized (lifecycleLock) {
            if (!running.getAndSet(false)) {
                return;
            }
            producerClient.shutdown();
            log.info(
                    "RocketMQ 点击统计生产者已关闭: producerGroup={}, topic={}",
                    properties.producerGroup(),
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
}
