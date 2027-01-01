package com.alksv1.campaignlink.shortlink.click;

import java.time.LocalDateTime;

public record ClickEventCommand(
        String appId,
        String bizType,
        String bizId,
        String shortCode,
        String userAgent,
        LocalDateTime clickedAt
) {
    public ClickEventCommand(String appId, String bizType, String bizId, String shortCode, String userAgent) {
        this(appId, bizType, bizId, shortCode, userAgent, null);
    }
}
