package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.campaign.management.Campaign;
import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;

@Component
public class PolicyOutbox {
    private static final Logger log = LoggerFactory.getLogger(PolicyOutbox.class);
    private final String appId;
    private final Clock clock;
    private final ObjectMapper json;
    private final OutboxMapper mapper;
    private final OutboxRelayScheduler relay;
    private final TaskExecutor executor;

    public PolicyOutbox(@Value("${campaign.app-id}") String appId, Clock clock, ObjectMapper json,
                        OutboxMapper mapper, OutboxRelayScheduler relay,
                        @Qualifier("policyExecutor") TaskExecutor executor) {
        this.appId = appId;
        this.clock = clock;
        this.json = json;
        this.mapper = mapper;
        this.relay = relay;
        this.executor = executor;
    }

    public void enqueue(Campaign campaign, boolean updateWindow) {
        String eventId = UUID.randomUUID().toString();
        var message = new BizPolicySyncMessage(eventId, appId, "MARKETING", Long.toString(campaign.id()),
                campaign.syncVersion(), campaign.policy(), campaign.startTime(), campaign.endTime(),
                updateWindow, clock.instant());
        mapper.insert(message, json.writeValueAsString(message), LocalDateTime.now(clock).withNano(0));
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    executor.execute(() -> dispatch(eventId, requestId));
                } catch (RuntimeException rejected) {
                    log.warn("Leaving committed event {} for polling", eventId, rejected);
                }
            }
        });
    }

    private void dispatch(String eventId, String requestId) {
        if (requestId != null) {
            MDC.put(RequestIdFilter.MDC_KEY, requestId);
        }
        try {
            relay.deliver(eventId);
        } catch (RuntimeException failure) {
            log.warn("Immediate relay failed for event {}", eventId, failure);
        } finally {
            MDC.remove(RequestIdFilter.MDC_KEY);
        }
    }
}
