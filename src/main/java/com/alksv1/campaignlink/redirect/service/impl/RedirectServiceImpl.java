package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;

@Service
public class RedirectServiceImpl implements RedirectService {

    private static final String STATUS_ACTIVE = "ACTIVE";

    private final TrackingLinkService trackingLinkService;
    private final CampaignService campaignService;
    private final Clock clock;

    public RedirectServiceImpl(
            TrackingLinkService trackingLinkService,
            CampaignService campaignService,
            Clock clock
    ) {
        this.trackingLinkService = trackingLinkService;
        this.campaignService = campaignService;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public RedirectTarget resolve(String shortCode) {
        TrackingLinkResponse trackingLink = trackingLinkService.getByShortCode(shortCode);
        if (!Objects.equals(shortCode, trackingLink.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

        CampaignResponse campaign = campaignService.getById(trackingLink.campaignId());

        if (!STATUS_ACTIVE.equals(trackingLink.status())) {
            throw RedirectUnavailableException.trackingLinkNotActive(trackingLink.status());
        }

        if (!STATUS_ACTIVE.equals(campaign.status())) {
            throw RedirectUnavailableException.campaignNotActive(campaign.status());
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (campaign.startAt() != null && now.isBefore(campaign.startAt())) {
            throw RedirectUnavailableException.campaignNotStarted(campaign.startAt());
        }
        if (campaign.endAt() != null && now.isAfter(campaign.endAt())) {
            throw RedirectUnavailableException.campaignExpired(campaign.endAt());
        }

        return new RedirectTarget(
                campaign.id(),
                trackingLink.id(),
                trackingLink.shortCode(),
                trackingLink.channel(),
                trackingLink.targetUrl()
        );
    }
}
