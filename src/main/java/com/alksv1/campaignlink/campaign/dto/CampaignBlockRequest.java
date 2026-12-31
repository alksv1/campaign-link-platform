package com.alksv1.campaignlink.campaign.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@Schema(description = "风控紧急封禁活动请求")
public record CampaignBlockRequest(
        @Schema(description = "风控封禁原因（必填，最长 255 字符）", example = "涉嫌违规诱导跳转")
        @NotBlank @Size(max = 255) String reason
) {
}
