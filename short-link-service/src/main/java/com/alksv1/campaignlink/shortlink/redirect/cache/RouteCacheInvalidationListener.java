package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Objects;

@Component
public class RouteCacheInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(RouteCacheInvalidationListener.class);

    private final RedisRouteCache redisRouteCache;
    private final LocalRouteCache localRouteCache;
    private final RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    public RouteCacheInvalidationListener(
            RedisRouteCache redisRouteCache,
            LocalRouteCache localRouteCache,
            RouteCacheInvalidationBroadcaster invalidationBroadcaster
    ) {
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.invalidationBroadcaster = Objects.requireNonNull(
                invalidationBroadcaster,
                "invalidationBroadcaster must not be null"
        );
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRouteCacheInvalidation(RouteCacheInvalidationEvent event) {
        if (event == null || event.shortCodes() == null || event.shortCodes().isEmpty()) {
            return;
        }
        List<String> shortCodes = event.shortCodes();
        if (shortCodes.size() == 1) {
            String shortCode = shortCodes.getFirst();
            if (shortCode == null || shortCode.isBlank()) {
                return;
            }
            evictSingle(shortCode, event.reason());
        } else {
            evictBatch(shortCodes, event.reason());
        }
    }

    private void evictSingle(String shortCode, String reason) {
        try {
            redisRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn("Failed L2 Redis eviction after commit: shortCode={}, reason={}", shortCode, reason, exception);
        }
        try {
            localRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn("Failed L1 Caffeine eviction after commit: shortCode={}, reason={}", shortCode, reason, exception);
        }
        publishInvalidation(List.of(shortCode), reason);
    }

    private void evictBatch(List<String> shortCodes, String reason) {
        try {
            redisRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn("Failed batch L2 Redis eviction after commit: count={}, reason={}", shortCodes.size(), reason, exception);
        }
        try {
            localRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn("Failed batch L1 Caffeine eviction after commit: count={}, reason={}", shortCodes.size(), reason, exception);
        }
        publishInvalidation(shortCodes, reason);
    }

    private void publishInvalidation(List<String> shortCodes, String reason) {
        try {
            invalidationBroadcaster.publish(shortCodes);
        } catch (RuntimeException exception) {
            log.warn("Failed cross-instance L1 invalidation broadcast: count={}, reason={}", shortCodes.size(), reason, exception);
        }
    }
}
