package com.alksv1.campaignlink.campaign.event;

/**
 * 活动风控封禁/解封领域事件（在数据库事务 {@code AFTER_COMMIT} 后清理 L2/L1 路由缓存并广播跨实例 L1 失效）。
 */
public record CampaignRiskControlEvent(
        long campaignId,
        boolean blocked
) {
}
