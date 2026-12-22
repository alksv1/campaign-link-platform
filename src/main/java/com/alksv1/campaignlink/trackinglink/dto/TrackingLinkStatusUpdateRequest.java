package com.alksv1.campaignlink.trackinglink.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record TrackingLinkStatusUpdateRequest(
        @NotNull @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|DISABLED") String status
) {
}
