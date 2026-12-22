package com.alksv1.campaignlink.campaign.dto;

import com.alksv1.campaignlink.campaign.entity.Campaign;

import java.time.LocalDateTime;

public record CampaignResponse(
        Long id, String name, String status,
        LocalDateTime startAt, LocalDateTime endAt,
        LocalDateTime createdAt, LocalDateTime updatedAt
) {
    public static CampaignResponse from(Campaign campaign) {
        return new CampaignResponse(campaign.getId(), campaign.getName(), campaign.getStatus(),
                campaign.getStartAt(), campaign.getEndAt(), campaign.getCreatedAt(), campaign.getUpdatedAt());
    }
}
