package com.alksv1.campaignlink.shortlink.redirect.dto;

public record RedirectTarget(
        String shortCode,
        String targetUrl,
        String appId,
        String bizType,
        String bizId
) {
}
