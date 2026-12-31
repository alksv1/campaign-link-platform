package com.alksv1.campaignlink.risk.event;

import java.time.Instant;

/**
 * 活动风控封禁/解封领域事件（在数据库事务 {@code AFTER_COMMIT} 后驱动双层封禁闸门、L2/L1 强删与热点降级）。
 */
public record CampaignRiskControlEvent(
        long campaignId,
        boolean blocked,
        long banVersion,
        String reason,
        Instant occurredAt
) {
}
