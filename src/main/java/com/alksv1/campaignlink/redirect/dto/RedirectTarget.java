package com.alksv1.campaignlink.redirect.dto;

public record RedirectTarget(
        String shortCode,
        String targetUrl,
        String bizType,
        String bizId
) {
}
