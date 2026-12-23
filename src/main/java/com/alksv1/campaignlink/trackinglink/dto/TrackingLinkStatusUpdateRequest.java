package com.alksv1.campaignlink.trackinglink.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

@Schema(description = "更新渠道短链状态请求")
public record TrackingLinkStatusUpdateRequest(
        @Schema(
                description = "目标短链状态",
                example = "ACTIVE",
                allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "DISABLED"}
        )
        @NotNull @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|DISABLED") String status
) {
}
