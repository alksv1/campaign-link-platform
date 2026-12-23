package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;
import java.util.Objects;

/**
 * 路由缓存主动失效监听器（Cache-Aside 写后删缓存）。
 * <p>
 * 为什么绑定在 {@link TransactionPhase#AFTER_COMMIT} 阶段执行：
 * 1. 若在数据库事务提交前就删除缓存，并发跳转读请求可能立刻回源数据库读到未提交的旧值并重新写回 Redis，产生脏缓存；
 * 2. 若写事务最终发生回滚，{@code AFTER_COMMIT} 不会被触发，避免无意义的缓存删除。
 * <p>
 * 为什么选择“删除缓存”而不是“更新缓存”：
 * 1. 单次活动更新可能影响大量短链，直接删除对应 Key 更轻量，无需逐条组装路由快照；
 * 2. 并发写场景下“先更库再更新缓存”容易因执行交错导致旧值覆盖新值，删除缓存后交由下一次读请求按需回源重建更安全。
 */
@Component
public class RouteCacheInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(RouteCacheInvalidationListener.class);

    private final TrackingLinkService trackingLinkService;
    private final RedisRouteCache redisRouteCache;

    public RouteCacheInvalidationListener(
            TrackingLinkService trackingLinkService,
            RedisRouteCache redisRouteCache
    ) {
        this.trackingLinkService = Objects.requireNonNull(trackingLinkService, "trackingLinkService must not be null");
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
    }

    /**
     * 短链状态变更事务提交后，精准删除该短码的 L2 Redis 路由缓存。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTrackingLinkStatusUpdated(TrackingLinkStatusUpdatedEvent event) {
        if (event == null) {
            return;
        }
        try {
            redisRouteCache.evict(event.shortCode());
        } catch (RuntimeException exception) {
            log.warn(
                    "短链状态变更后主动失效 L2 Redis 路由缓存失败，已忽略以保障写接口成功响应: trackingLinkId={}, shortCode={}",
                    event.trackingLinkId(),
                    event.shortCode(),
                    exception
            );
        }
    }

    /**
     * 活动变更事务提交后，查询该活动名下所有短码并分批删除对应的 L2 Redis 路由缓存。
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCampaignUpdated(CampaignUpdatedEvent event) {
        if (event == null) {
            return;
        }
        try {
            List<String> shortCodes = trackingLinkService.listShortCodesByCampaignId(event.campaignId());
            if (shortCodes == null || shortCodes.isEmpty()) {
                return;
            }
            redisRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn(
                    "活动更新后主动失效 L2 Redis 路由缓存失败，已忽略以保障写接口成功响应: campaignId={}",
                    event.campaignId(),
                    exception
            );
        }
    }
}
