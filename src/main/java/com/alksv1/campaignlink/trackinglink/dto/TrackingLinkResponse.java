package com.alksv1.campaignlink.trackinglink.dto;

import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

@Schema(description = "渠道短链响应")
public record TrackingLinkResponse(
        @Schema(description = "短链 ID", example = "10") Long id,
        @Schema(description = "所属活动 ID", example = "1") Long campaignId,
        @Schema(description = "投放渠道标识", example = "wechat") String channel,
        @Schema(description = "8 位全局唯一短码（区分大小写）", example = "aB3xK9mQ") String shortCode,
        @Schema(description = "目标落地页 URL", example = "https://example.com/landing?utm_source=wechat") String targetUrl,
        @Schema(
                description = "短链状态",
                example = "ACTIVE",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "DISABLED"}
        ) String status,
        @Schema(description = "创建时间", example = "2026-03-01T08:10:00") LocalDateTime createdAt,
        @Schema(description = "最后更新时间", example = "2026-03-01T08:15:00") LocalDateTime updatedAt
) {
    public static TrackingLinkResponse from(TrackingLink trackingLink) {
        return new TrackingLinkResponse(
                trackingLink.getId(),
                trackingLink.getCampaignId(),
                trackingLink.getChannel(),
                trackingLink.getShortCode(),
                trackingLink.getTargetUrl(),
                trackingLink.getStatus(),
                trackingLink.getCreatedAt(),
                trackingLink.getUpdatedAt()
        );
    }
}
