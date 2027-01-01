package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Objects;

@Component
public class RouteBloomFilterEventListener {

    private static final Logger log = LoggerFactory.getLogger(RouteBloomFilterEventListener.class);

    private final RouteBloomFilter routeBloomFilter;

    public RouteBloomFilterEventListener(RouteBloomFilter routeBloomFilter) {
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onShortLinkCreated(ShortLinkCreatedEvent event) {
        if (event == null || event.shortCode() == null || event.shortCode().isBlank()) {
            return;
        }
        try {
            routeBloomFilter.add(event.shortCode());
        } catch (RuntimeException exception) {
            log.warn(
                    "Failed to register newly created short code in Redis Bloom filter: shortLinkId={}, shortCode={}",
                    event.shortLinkId(),
                    event.shortCode(),
                    exception
            );
        }
    }
}
