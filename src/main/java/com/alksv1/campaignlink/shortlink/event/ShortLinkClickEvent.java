package com.alksv1.campaignlink.shortlink.event;

import java.time.LocalDateTime;

/**
 * 通用短链点击事件（不包含营销域专属字段，由下游业务适配器按 {@code bizType/bizId} 消费归因）。
 */
public record ShortLinkClickEvent(
        String shortCode,
        String bizType,
        String bizId,
        LocalDateTime clickedAt,
        String clientIp,
        String userAgent,
        String referer
) {
}
