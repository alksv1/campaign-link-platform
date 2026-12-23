package com.alksv1.campaignlink.redirect.cache;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;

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
    public static RouteSnapshot from(TrackingLinkResponse trackingLink, CampaignResponse campaign) {
        return new RouteSnapshot(
                campaign.id(),
                trackingLink.id(),
                trackingLink.shortCode(),
                trackingLink.channel(),
                trackingLink.targetUrl(),
                trackingLink.status(),
                campaign.status(),
                campaign.startAt(),
                campaign.endAt()
        );
    }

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
