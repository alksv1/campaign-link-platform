package com.alksv1.campaignlink.common.contract.shortlink;

import com.alksv1.campaignlink.common.util.TargetUrlValidator;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

public record CreateShortLinkRequest(
        @NotBlank @Size(max = 64) String requestId,
        @Size(max = 64) String appId,
        @NotBlank @Size(max = 64) String bizType,
        @NotBlank @Size(max = 128) String bizId,
        @NotBlank @Size(max = TargetUrlValidator.MAX_LENGTH) String targetUrl,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        ShortLinkStatus status,
        ShortLinkPolicyStatus policyStatus,
        LocalDateTime policyValidFrom,
        LocalDateTime policyValidUntil,
        @Min(0) Long syncVersion
) {
    public static final String DEFAULT_APP_ID = "default";

    public CreateShortLinkRequest {
        policyStatus = policyStatus == null ? ShortLinkPolicyStatus.NORMAL : policyStatus;
        syncVersion = syncVersion == null ? 0L : syncVersion;
    }

    public CreateShortLinkRequest(String requestId, String appId, String bizType, String bizId, String targetUrl,
                                  LocalDateTime validFrom, LocalDateTime validUntil, ShortLinkStatus status) {
        this(requestId, appId, bizType, bizId, targetUrl, validFrom, validUntil, status, null, null, null, null);
    }

    public String resolvedAppId() {
        return (appId == null || appId.isBlank()) ? DEFAULT_APP_ID : appId.trim();
    }

    public ShortLinkStatus resolvedStatus() {
        return status == null ? ShortLinkStatus.ACTIVE : status;
    }

    @AssertTrue(message = "targetUrl must be a safe http/https URL within 2048 ASCII characters")
    public boolean isTargetUrlValid() {
        if (targetUrl == null || targetUrl.isBlank()) {
            return true;
        }
        return TargetUrlValidator.isValid(targetUrl);
    }

    @AssertTrue(message = "validUntil must not be before validFrom")
    public boolean isValidWindow() {
        return validFrom == null || validUntil == null || !validUntil.isBefore(validFrom);
    }

    @AssertTrue(message = "policyValidUntil must not be before policyValidFrom")
    public boolean isPolicyWindowValid() {
        return policyValidFrom == null || policyValidUntil == null || !policyValidUntil.isBefore(policyValidFrom);
    }
}
