package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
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
    private final RedisRouteCache redisRouteCache;
    private final Clock clock;

    public RedirectServiceImpl(
            TrackingLinkService trackingLinkService,
            CampaignService campaignService,
            RedisRouteCache redisRouteCache,
            Clock clock
    ) {
        this.trackingLinkService = trackingLinkService;
        this.campaignService = campaignService;
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public RedirectTarget resolve(String shortCode) {
        RouteSnapshot snapshot = redisRouteCache.get(shortCode)
                .orElseGet(() -> loadAndCacheSnapshot(shortCode));

        return validateAndBuildTarget(snapshot);
    }

    private RouteSnapshot loadAndCacheSnapshot(String shortCode) {
        TrackingLinkResponse trackingLink = trackingLinkService.getByShortCode(shortCode);
        if (!Objects.equals(shortCode, trackingLink.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

        CampaignResponse campaign = campaignService.getById(trackingLink.campaignId());
        RouteSnapshot snapshot = RouteSnapshot.from(trackingLink, campaign);
        redisRouteCache.put(snapshot);
        return snapshot;
    }

    private RedirectTarget validateAndBuildTarget(RouteSnapshot snapshot) {
        if (!STATUS_ACTIVE.equals(snapshot.linkStatus())) {
            throw RedirectUnavailableException.trackingLinkNotActive(snapshot.linkStatus());
        }

        if (!STATUS_ACTIVE.equals(snapshot.campaignStatus())) {
            throw RedirectUnavailableException.campaignNotActive(snapshot.campaignStatus());
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (snapshot.startAt() != null && now.isBefore(snapshot.startAt())) {
            throw RedirectUnavailableException.campaignNotStarted(snapshot.startAt());
        }
        if (snapshot.endAt() != null && now.isAfter(snapshot.endAt())) {
            throw RedirectUnavailableException.campaignExpired(snapshot.endAt());
        }

        return snapshot.toRedirectTarget();
    }
}
