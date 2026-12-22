package com.alksv1.campaignlink.campaign.dto;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public record CampaignCreateRequest(
        @NotBlank @Size(max = 128) String name,
        @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|ENDED") String status,
        LocalDateTime startAt,
        LocalDateTime endAt
) {
    @AssertTrue(message = "结束时间必须晚于开始时间")
    public boolean isTimeRangeValid() {
        return startAt == null || endAt == null || endAt.isAfter(startAt);
    }
}
