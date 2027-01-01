package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class OutboxRelayScheduler {
    private static final Logger log = LoggerFactory.getLogger(OutboxRelayScheduler.class);
    private final OutboxMapper mapper;
    private final Clock clock;
    private final ObjectMapper json;
    private final PolicyPublisher publisher;
    private final TransactionTemplate transaction;
    private final AtomicLong pendingCount = new AtomicLong();
    private final AtomicLong deadCount = new AtomicLong();
    private final Counter published;
    private final Counter failed;
    private final Counter dead;

    public OutboxRelayScheduler(OutboxMapper mapper, Clock clock, ObjectMapper json, PolicyPublisher publisher,
                                PlatformTransactionManager manager, MeterRegistry metrics) {
        this.mapper = mapper;
        this.clock = clock;
        this.json = json;
        this.publisher = publisher;
        this.transaction = new TransactionTemplate(manager);
        // Avoid range locks blocking concurrent outbox inserts while the relay sends.
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        metrics.gauge("campaign.outbox.pending", pendingCount);
        metrics.gauge("campaign.outbox.dead", deadCount);
        published = metrics.counter("campaign.outbox.delivery", "result", "published");
        failed = metrics.counter("campaign.outbox.delivery", "result", "failed");
        dead = metrics.counter("campaign.outbox.delivery", "result", "dead");
    }

    @Scheduled(fixedDelayString = "${campaign.policy-sync.poll-ms:1000}",
            initialDelayString = "${campaign.policy-sync.poll-ms:1000}")
    public void poll() {
        // Scope a lock and transaction to one send, even during a downstream outage.
        for (int i = 0; i < 20; i++) {
            if (!deliver(null)) {
                break;
            }
        }
        refreshCounts();
    }

    public void refreshCounts() {
        try {
            pendingCount.set(mapper.count("PENDING"));
            deadCount.set(mapper.count("DEAD"));
        } catch (RuntimeException failure) {
            log.warn("Failed to refresh outbox backlog gauges", failure);
        }
    }

    public boolean deliver(String eventId) {
        return transaction.execute(status -> {
            var events = mapper.lockDue(eventId, LocalDateTime.now(clock), 1);
            if (events.isEmpty()) {
                return false;
            }
            var event = events.getFirst();
            try {
                publisher.publish(json.readValue(event.payload(), BizPolicySyncMessage.class));
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                recordFailure(event, failure);
                return true;
            }
            mapper.published(event.id());
            published.increment();
            return true;
        });
    }

    private void recordFailure(OutboxMapper.Event event, Exception failure) {
        int attempt = event.retryCount() + 1;
        boolean exhausted = attempt >= event.maxRetries();
        long seconds = 1L << Math.min(attempt, 10);
        String error = failure.toString();
        mapper.failed(event.id(), exhausted ? "DEAD" : "PENDING", LocalDateTime.now(clock).plusSeconds(seconds),
                error.substring(0, Math.min(512, error.length())));
        failed.increment();
        if (exhausted) {
            dead.increment();
            log.error("Policy event {} is DEAD after {} attempts", event.eventId(), attempt, failure);
        } else {
            log.warn("Retrying policy event {} after {} seconds", event.eventId(), seconds, failure);
        }
    }
}
