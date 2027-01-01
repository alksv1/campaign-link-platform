package com.alksv1.campaignlink.shortlink.click;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;
import com.alksv1.campaignlink.shortlink.messaging.JsonMessageCodec;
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

@Service
@ConditionalOnProperty(
        prefix = "short-link.click-events",
        name = "mode",
        havingValue = "rocketmq"
)
public class RocketMqClickStatsBatchDispatcher implements ClickStatsBatchDispatcher, SmartLifecycle, AutoCloseable {

    public static final String PRODUCE_METRIC = "short_link.click_events.mq.produce";
    public static final String PRODUCE_LATENCY_METRIC = "short_link.click_events.mq.produce.latency";
    public static final String RESULT_TAG = "result";
    public static final int LIFECYCLE_PHASE = -100;

    private static final Logger log = LoggerFactory.getLogger(RocketMqClickStatsBatchDispatcher.class);

    private final ClickEventsRocketMqProperties properties;
    private final JsonMessageCodec messageCodec;
    private final RocketMqProducerClient producerClient;
    private final Counter produceSuccessCounter;
    private final Counter produceFailedCounter;
    private final Timer produceLatencyTimer;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public RocketMqClickStatsBatchDispatcher(
            ClickEventsRocketMqProperties properties,
            JsonMessageCodec messageCodec,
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
    public void dispatch(ClickStatsBatchMessage batch) {
        if (batch == null) {
            throw new IllegalArgumentException("batch must not be null");
        }
        if (batch.items().isEmpty()) {
            throw new IllegalArgumentException("batch items must not be empty");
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
            log.warn("Failed to encode ClickStatsBatchMessage: batchId={}, itemCount={}", batch.batchId(), batch.items().size(), exception);
            throw exception;
        }

        String tag = batch.bizType();
        Message message = new Message(properties.topic(), tag, batch.batchId(), payload);
        long sendTimeoutMillis = Math.max(1L, properties.sendTimeout().toMillis());
        long startNanos = System.nanoTime();
        SendResult sendResult;
        try {
            sendResult = producerClient.send(message, sendTimeoutMillis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            produceFailedCounter.increment();
            log.warn("Interrupted sending click stats batch to RocketMQ: batchId={}, topic={}, tag={}", batch.batchId(), properties.topic(), tag, interruptedException);
            throw new IllegalStateException(
                    "Interrupted while sending click stats batch " + batch.batchId() + " to RocketMQ",
                    interruptedException
            );
        } catch (MQClientException | RemotingException | MQBrokerException | RuntimeException exception) {
            produceFailedCounter.increment();
            log.warn(
                    "Failed sending click stats batch to RocketMQ: batchId={}, topic={}, tag={}, timeoutMs={}",
                    batch.batchId(),
                    properties.topic(),
                    tag,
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
                    "RocketMQ returned non-SEND_OK status for click stats batch: batchId={}, topic={}, tag={}, status={}",
                    batch.batchId(),
                    properties.topic(),
                    tag,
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
                        "RocketMQ click stats producer started: producerGroup={}, namesrvAddr={}, topic={}, sendTimeoutMs={}",
                        properties.producerGroup(),
                        properties.namesrvAddr(),
                        properties.topic(),
                        properties.sendTimeout().toMillis()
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
            log.info("RocketMQ click stats producer stopped: producerGroup={}, topic={}", properties.producerGroup(), properties.topic());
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
