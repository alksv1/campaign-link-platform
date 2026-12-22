package com.alksv1.campaignlink.stats.dto;

import java.time.LocalDateTime;

public record ClickEventRecordCommand(
        Long campaignId,
        Long trackingLinkId,
        String shortCode,
        String channel,
        String referer,
        String userAgent,
        String clientIp,
        LocalDateTime clickedAt
) {
    public ClickEventRecordCommand(
            Long campaignId,
            Long trackingLinkId,
            String shortCode,
            String channel,
            String referer,
            String userAgent,
            String clientIp
    ) {
        this(campaignId, trackingLinkId, shortCode, channel, referer, userAgent, clientIp, null);
    }
}
