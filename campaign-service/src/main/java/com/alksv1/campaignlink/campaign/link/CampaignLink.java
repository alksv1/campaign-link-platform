package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;

import java.time.LocalDateTime;

public record CampaignLink(long id, String requestId, long campaignId, String channel, String shortCode,
                           String targetUrl, ShortLinkStatus status, LocalDateTime validFrom, LocalDateTime validUntil,
                           LocalDateTime createdAt, LocalDateTime updatedAt) {

    public record Input(String channel, String targetUrl, LocalDateTime validFrom, LocalDateTime validUntil) {}
}
