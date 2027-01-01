package com.alksv1.campaignlink.common.contract.shortlink;

import com.alksv1.campaignlink.common.util.TargetUrlValidator;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record UpdateTargetUrlRequest(
        @NotBlank @Size(max = TargetUrlValidator.MAX_LENGTH) String targetUrl
) {
    @AssertTrue(message = "targetUrl must be a safe http/https URL within 2048 ASCII characters")
    public boolean isTargetUrlValid() {
        if (targetUrl == null || targetUrl.isBlank()) {
            return true;
        }
        return TargetUrlValidator.isValid(targetUrl);
    }
}
