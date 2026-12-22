package com.alksv1.campaignlink.trackinglink.dto;

import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;

import java.time.LocalDateTime;

public record TrackingLinkResponse(
        Long id,
        Long campaignId,
        String channel,
        String shortCode,
        String targetUrl,
        String status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public static TrackingLinkResponse from(TrackingLink trackingLink) {
        return new TrackingLinkResponse(
                trackingLink.getId(),
                trackingLink.getCampaignId(),
                trackingLink.getChannel(),
                trackingLink.getShortCode(),
                trackingLink.getTargetUrl(),
                trackingLink.getStatus(),
                trackingLink.getCreatedAt(),
                trackingLink.getUpdatedAt()
        );
    }
}
