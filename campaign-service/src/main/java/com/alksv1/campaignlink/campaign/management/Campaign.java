package com.alksv1.campaignlink.campaign.management;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.Objects;

public record Campaign(long id, String name, String description, Status status, LocalDateTime startTime,
                       LocalDateTime endTime, long syncVersion, LocalDateTime createdAt, LocalDateTime updatedAt) {
    public enum Status { DRAFT, ACTIVE, PAUSED, ENDED, BLOCKED }

    public record Input(@NotBlank @Size(max = 128) String name, @Size(max = 512) String description,
                        Status status, LocalDateTime startTime, LocalDateTime endTime) {
        public Input {
            validateWindow(startTime, endTime);
        }
    }

    public static void validateWindow(LocalDateTime start, LocalDateTime end) {
        if (start != null && end != null && end.isBefore(start)) {
            throw new IllegalArgumentException("End precedes start");
        }
    }

    public ShortLinkPolicyStatus policy() {
        return status == Status.ACTIVE ? ShortLinkPolicyStatus.NORMAL : ShortLinkPolicyStatus.BLOCKED;
    }

    public boolean windowChanged(Campaign previous) {
        return !Objects.equals(startTime, previous.startTime) || !Objects.equals(endTime, previous.endTime);
    }
}
