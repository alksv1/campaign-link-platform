package com.alksv1.campaignlink.campaign.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Pattern;

@Schema(description = "解除活动风控封禁请求")
public record CampaignUnblockRequest(
        @Schema(
                description = "解封后的目标状态（可选，默认 PAUSED，仅允许 PAUSED 或 ACTIVE）",
                example = "PAUSED",
                defaultValue = "PAUSED",
                allowableValues = {"PAUSED", "ACTIVE"},
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Pattern(regexp = "PAUSED|ACTIVE") String targetStatus
) {
    public String resolvedTargetStatus() {
        return targetStatus == null ? "PAUSED" : targetStatus;
    }
}
