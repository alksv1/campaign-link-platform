package com.alksv1.campaignlink.campaign.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

@Schema(description = "创建营销活动请求")
public record CampaignCreateRequest(
        @Schema(description = "活动名称（最长 128 字符）", example = "春季大促活动")
        @NotBlank @Size(max = 128) String name,
        @Schema(
                description = "活动状态（可选，默认 DRAFT）",
                example = "DRAFT",
                defaultValue = "DRAFT",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "ENDED"},
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|ENDED") String status,
        @Schema(
                description = "活动开始时间（可选，ISO-8601 本地时间）",
                example = "2026-03-01T09:00:00",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        LocalDateTime startAt,
        @Schema(
                description = "活动结束时间（可选，ISO-8601 本地时间；若与开始时间同时提供则须晚于开始时间）",
                example = "2026-03-08T09:00:00",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED
        )
        LocalDateTime endAt
) {
    @AssertTrue(message = "结束时间必须晚于开始时间")
    public boolean isTimeRangeValid() {
        return startAt == null || endAt == null || endAt.isAfter(startAt);
    }
}
