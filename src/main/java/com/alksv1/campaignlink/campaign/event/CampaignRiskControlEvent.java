package com.alksv1.campaignlink.campaign.event;

import java.util.List;

/**
 * 活动封禁/解封领域事件（在数据库事务内携带受影响短码列表，供 {@code AFTER_COMMIT} 监听器直接清理 L2/L1 并广播失效）。
 */
public record CampaignRiskControlEvent(
        long campaignId,
        boolean blocked,
        List<String> shortCodes
) {

    public CampaignRiskControlEvent {
        shortCodes = shortCodes == null ? List.of() : List.copyOf(shortCodes);
    }
}
