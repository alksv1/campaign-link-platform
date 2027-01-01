package com.alksv1.campaignlink.common.contract.shortlink;

import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public record BatchSyncPolicyRequest(
        @Size(max = 64) String appId,
        @NotBlank @Size(max = 64) String bizType,
        @NotBlank @Size(max = 128) String bizId,
        @NotNull @Min(1) Long syncVersion,
        @NotNull ShortLinkPolicyStatus policyStatus,
        LocalDateTime validFrom,
        LocalDateTime validUntil
) {
    public static BatchSyncPolicyRequest from(BizPolicySyncMessage message) {
        return new BatchSyncPolicyRequest(message.appId(), message.bizType(), message.bizId(),
                message.syncVersion(), message.policyStatus(), message.validFrom(), message.validUntil());
    }

    public String resolvedAppId() {
        return (appId == null || appId.isBlank()) ? CreateShortLinkRequest.DEFAULT_APP_ID : appId.trim();
    }

    @AssertTrue(message = "validUntil must not be before validFrom")
    public boolean isValidWindow() {
        return validFrom == null || validUntil == null || !validUntil.isBefore(validFrom);
    }
}
