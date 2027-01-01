package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.campaign.event.CampaignRiskControlEvent;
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
 * 路由缓存主动失效监听器（{@link TransactionPhase#AFTER_COMMIT}）：
 * 按「删 L2 Redis -> 删本机 L1 Caffeine -> Redis Pub/Sub 广播对等实例 L1 失效」顺序执行，
 * 任一步骤异常均记录告警并继续后续步骤，确保不破坏已提交的写事务响应。
 */
@Component
public class RouteCacheInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(RouteCacheInvalidationListener.class);

    private final TrackingLinkService trackingLinkService;
    private final RedisRouteCache redisRouteCache;
    private final LocalRouteCache localRouteCache;
    private final RouteCacheInvalidationBroadcaster invalidationBroadcaster;

    public RouteCacheInvalidationListener(
            TrackingLinkService trackingLinkService,
            RedisRouteCache redisRouteCache,
            LocalRouteCache localRouteCache,
            RouteCacheInvalidationBroadcaster invalidationBroadcaster
    ) {
        this.trackingLinkService = Objects.requireNonNull(trackingLinkService, "trackingLinkService must not be null");
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.invalidationBroadcaster = Objects.requireNonNull(
                invalidationBroadcaster,
                "invalidationBroadcaster must not be null"
        );
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTrackingLinkStatusUpdated(TrackingLinkStatusUpdatedEvent event) {
        if (event == null || event.shortCode() == null || event.shortCode().isBlank()) {
            return;
        }
        String shortCode = event.shortCode();
        try {
            redisRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链状态变更后主动失效 L2 Redis 路由缓存失败，已忽略并继续清理 L1: trackingLinkId={}, shortCode={}",
                    event.trackingLinkId(),
                    shortCode,
                    exception
            );
        }
        try {
            localRouteCache.evict(shortCode);
        } catch (RuntimeException exception) {
            log.warn(
                    "短链状态变更后主动失效 L1 本地路由缓存失败，已忽略: trackingLinkId={}, shortCode={}",
                    event.trackingLinkId(),
                    shortCode,
                    exception
            );
        }
        publishInvalidation(List.of(shortCode), "trackingLinkId=" + event.trackingLinkId());
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCampaignUpdated(CampaignUpdatedEvent event) {
        if (event == null) {
            return;
        }
        evictCampaignShortCodes(event.campaignId(), "campaign_updated");
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCampaignRiskControl(CampaignRiskControlEvent event) {
        if (event == null) {
            return;
        }
        evictCampaignShortCodes(event.campaignId(), event.blocked() ? "campaign_blocked" : "campaign_unblocked");
    }

    private void evictCampaignShortCodes(long campaignId, String trigger) {
        List<String> shortCodes;
        try {
            shortCodes = trackingLinkService.listShortCodesByCampaignId(campaignId);
        } catch (RuntimeException exception) {
            log.warn(
                    "活动变更后查询短码列表失败，已跳过路由缓存失效: campaignId={}, trigger={}",
                    campaignId,
                    trigger,
                    exception
            );
            return;
        }
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        try {
            redisRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn(
                    "活动变更后批量失效 L2 Redis 路由缓存失败，已忽略并继续清理 L1: campaignId={}, trigger={}",
                    campaignId,
                    trigger,
                    exception
            );
        }
        try {
            localRouteCache.evictAll(shortCodes);
        } catch (RuntimeException exception) {
            log.warn(
                    "活动变更后批量失效 L1 本地路由缓存失败，已忽略: campaignId={}, trigger={}",
                    campaignId,
                    trigger,
                    exception
            );
        }
        publishInvalidation(shortCodes, "campaignId=" + campaignId + ", trigger=" + trigger);
    }

    private void publishInvalidation(List<String> shortCodes, String context) {
        try {
            invalidationBroadcaster.publish(shortCodes);
        } catch (RuntimeException exception) {
            log.warn("发布跨实例 L1 路由失效广播失败，已忽略: {}", context, exception);
        }
    }
}
