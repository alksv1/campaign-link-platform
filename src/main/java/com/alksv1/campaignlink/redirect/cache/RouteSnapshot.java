package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.redirect.dto.RedirectTarget;

import java.time.LocalDateTime;

public record RouteSnapshot(
        Long campaignId,
        Long trackingLinkId,
        String shortCode,
        String channel,
        String targetUrl,
        String linkStatus,
        String campaignStatus,
        LocalDateTime startAt,
        LocalDateTime endAt
) {
    public RedirectTarget toRedirectTarget() {
        return new RedirectTarget(
                campaignId,
                trackingLinkId,
                shortCode,
                channel,
                targetUrl
        );
    }
}
