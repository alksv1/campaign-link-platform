package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.shortlink.event.ShortLinkBatchSyncedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkStatusUpdatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Objects;

/**
 * 路由缓存主动失效监听器（{@link TransactionPhase#AFTER_COMMIT}）：
 * 仅监听 {@code shortlink} 核心域事件，使用事务内预查的短码列表按
 * 「删 L2 Redis -> 删本机 L1 Caffeine -> Redis Pub/Sub 广播对等实例 L1 失效」顺序执行，
 * 不在提交回调中访问数据库，任一步骤异常均记录告警并继续后续步骤，确保不破坏已提交的写事务响应。
 */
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
    public void onShortLinkStatusUpdated(ShortLinkStatusUpdatedEvent event) {
        if (event == null || event.shortCode() == null || event.shortCode().isBlank()) {
            return;
        }
        String shortCode = event.shortCode();
        try {
            redisRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链状态变更后主动失效 L2 Redis 路由缓存失败，已忽略并继续清理 L1: shortCode={}",
                    shortCode,
                    exception
            );
        }
        try {
            localRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链状态变更后主动失效 L1 本地路由缓存失败，已忽略: shortCode={}",
                    shortCode,
                    exception
            );
        }
        publishInvalidation(List.of(shortCode), "shortCode=" + shortCode);
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onShortLinkBatchSynced(ShortLinkBatchSyncedEvent event) {
        if (event == null || event.shortCodes() == null || event.shortCodes().isEmpty()) {
            return;
        }
        List<String> shortCodes = event.shortCodes();
        try {
            redisRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链批量同步后失效 L2 Redis 路由缓存失败，已忽略并继续清理 L1: bizType={}, bizId={}, trigger={}",
                    event.bizType(),
                    event.bizId(),
                    event.trigger(),
                    exception
            );
        }
        try {
            localRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链批量同步后失效 L1 本地路由缓存失败，已忽略: bizType={}, bizId={}, trigger={}",
                    event.bizType(),
                    event.bizId(),
                    event.trigger(),
                    exception
            );
        }
        publishInvalidation(
                shortCodes,
                "bizType=" + event.bizType() + ", bizId=" + event.bizId() + ", trigger=" + event.trigger()
        );
    }

    private void publishInvalidation(List<String> shortCodes, String context) {
        try {
            invalidationBroadcaster.publish(shortCodes);
        } catch (RuntimeException exception) {
            log.warn("发布跨实例 L1 路由失效广播失败，已忽略: {}", context, exception);
        }
    }
}
