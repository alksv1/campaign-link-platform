package com.alksv1.campaignlink.campaign.event;

import java.util.List;

/**
 * 活动更新领域事件。
 * <p>
 * 由 {@code CampaignServiceImpl#update} 在数据库更新事务内携带受影响短码列表发布，
 * 供 {@code RouteCacheInvalidationListener} 在 {@code AFTER_COMMIT} 阶段直接执行
 * L2/L1 路由缓存失效与 Pub/Sub 广播，避免提交后再查询数据库。
 */
public record CampaignUpdatedEvent(long campaignId, List<String> shortCodes) {

    public CampaignUpdatedEvent {
        shortCodes = shortCodes == null ? List.of() : List.copyOf(shortCodes);
    }
}
