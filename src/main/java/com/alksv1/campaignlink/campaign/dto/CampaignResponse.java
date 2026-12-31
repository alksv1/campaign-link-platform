package com.alksv1.campaignlink.campaign.dto;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;

@Schema(description = "营销活动响应")
public record CampaignResponse(
        @Schema(description = "活动 ID", example = "1") Long id,
        @Schema(description = "活动名称", example = "春季大促活动") String name,
        @Schema(
                description = "活动状态",
                example = "ACTIVE",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "ENDED", "BLOCKED", "BANNED"}
        ) String status,
        @Schema(description = "风控封禁单调递增版本号", example = "0") long banVersion,
        @Schema(
                description = "风控封禁原因（仅 status=BLOCKED 时有值）",
                example = "涉嫌违规诱导跳转",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        ) String blockReason,
        @Schema(
                description = "风控封禁时间（仅 status=BLOCKED 时有值）",
                example = "2026-03-01T10:00:00",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        ) LocalDateTime blockedAt,
        @Schema(
                description = "活动开始时间（可选，未设置时为 null）",
                example = "2026-03-01T09:00:00",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        ) LocalDateTime startAt,
        @Schema(
                description = "活动结束时间（可选，未设置时为 null）",
                example = "2026-03-08T09:00:00",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        ) LocalDateTime endAt,
        @Schema(description = "创建时间", example = "2026-03-01T08:00:00") LocalDateTime createdAt,
        @Schema(description = "最后更新时间", example = "2026-03-01T08:30:00") LocalDateTime updatedAt
) {
    public static CampaignResponse from(Campaign campaign) {
        return new CampaignResponse(
                campaign.getId(),
                campaign.getName(),
                campaign.getStatus(),
                campaign.getBanVersion(),
                campaign.getBlockReason(),
                campaign.getBlockedAt(),
                campaign.getStartAt(),
                campaign.getEndAt(),
                campaign.getCreatedAt(),
                campaign.getUpdatedAt()
        );
    }
}
