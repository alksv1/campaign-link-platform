package com.alksv1.campaignlink.redirect.dto;

public record RedirectTarget(
        Long campaignId,
        Long trackingLinkId,
        String shortCode,
        String channel,
        String targetUrl
) {
}
