package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.redirect.dto.RedirectTarget;

import java.time.LocalDateTime;

public record RouteSnapshot(
        String shortCode,
        String targetUrl,
        ShortLinkStatus status,
        ShortLinkPolicyStatus policyStatus,
        LocalDateTime validFrom,
        LocalDateTime validUntil,
        String appId,
        String bizType,
        String bizId
) {
    public RedirectTarget toRedirectTarget() {
        return new RedirectTarget(shortCode, targetUrl, appId, bizType, bizId);
    }
}
