package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.campaign.management.Campaign;
import com.alksv1.campaignlink.campaign.management.CampaignService;
import com.alksv1.campaignlink.campaign.web.ApiException;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.contract.shortlink.*;
import com.alksv1.campaignlink.common.util.ShortCodeValidator;
import com.alksv1.campaignlink.common.util.TargetUrlValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class CampaignLinkService {
    private static final Logger log = LoggerFactory.getLogger(CampaignLinkService.class);
    private final CampaignService campaigns;
    private final LinkMapper links;
    private final ShortLinkInternalClient client;
    private final TransactionTemplate transaction;
    private final LinkBindings bindings;
    private final String appId;

    public CampaignLinkService(CampaignService campaigns, LinkMapper links, ShortLinkInternalClient client,
                               TransactionTemplate transaction, LinkBindings bindings,
                               @Value("${campaign.app-id}") String appId) {
        this.campaigns = campaigns;
        this.links = links;
        this.client = client;
        this.transaction = transaction;
        this.bindings = bindings;
        this.appId = appId;
    }

    public CampaignLink create(long campaignId, String key, CampaignLink.Input input) {
        String requestId = key == null ? UUID.randomUUID().toString() : key.trim();
        validateText(requestId);
        CampaignLink existing = replay(campaignId, requestId);
        if (existing != null) {
            return existing;
        }
        Campaign before = campaigns.find(campaignId);
        requireOpen(before);
        Assert.hasText(input.channel(), "Channel required");
        String channel = input.channel().trim();
        validateText(channel);
        String url = TargetUrlValidator.normalize(input.targetUrl());
        LocalDateTime from = input.validFrom() == null ? before.startTime() : input.validFrom();
        LocalDateTime until = input.validUntil() == null ? before.endTime() : input.validUntil();
        Campaign.validateWindow(from, until);
        var request = new CreateShortLinkRequest(requestId, appId, "MARKETING", Long.toString(campaignId),
                url, from, until, ShortLinkStatus.ACTIVE);
        ShortLinkResponse remote = client.create(request);
        // The remote idempotency key is global. Never adopt or disable another campaign's link.
        if (!appId.equals(remote.appId()) || !request.bizType().equals(remote.bizType())
                || !request.bizId().equals(remote.bizId()) || !requestId.equals(remote.requestId())) {
            throw new ApiException(ErrorCode.CAMPAIGN_CONFLICT);
        }

        CampaignLink saved;
        try {
            saved = transaction.execute(status -> persist(before, channel, remote));
        } catch (ApiException conflict) {
            if (!compensate(remote.shortCode()) && conflict.code() == ErrorCode.CAMPAIGN_CONFLICT) {
                retryClosedPolicy(campaignId);
            }
            throw conflict;
        } catch (DuplicateKeyException duplicate) {
            CampaignLink winner = replay(campaignId, requestId);
            if (winner != null) {
                return winner;
            }
            compensate(remote.shortCode());
            throw duplicate;
        } catch (RuntimeException failure) {
            compensate(remote.shortCode());
            throw failure;
        }
        bindings.remember(saved);
        return saved;
    }

    private CampaignLink persist(Campaign before, String channel, ShortLinkResponse remote) {
        Campaign current = campaigns.lock(before.id());
        CampaignLink concurrent = replay(current.id(), remote.requestId());
        if (concurrent != null) {
            return concurrent;
        }
        requireOpen(current);
        links.insert(current.id(), channel, remote);
        // A pause and resume can advance the version while leaving the final status unchanged.
        if (current.status() != before.status() || current.windowChanged(before)
                || current.policy() != remote.policyStatus() || current.syncVersion() != before.syncVersion()) {
            campaigns.sync(current);
        }
        return find(remote.shortCode());
    }

    private boolean compensate(String code) {
        try {
            client.updateStatus(code, ShortLinkStatus.DISABLED);
            return true;
        } catch (RuntimeException failure) {
            log.warn("Compensation failed for short code {}", code, failure);
            return false;
        }
    }

    private void retryClosedPolicy(long campaignId) {
        // The original block event may have reached the redirect service before it created the link.
        try {
            transaction.executeWithoutResult(status -> {
                Campaign current = campaigns.lock(campaignId);
                if (current.policy() == ShortLinkPolicyStatus.BLOCKED) {
                    campaigns.sync(current);
                }
            });
        } catch (RuntimeException failure) {
            log.warn("Failed to enqueue compensating policy for campaign {}", campaignId, failure);
        }
    }

    private CampaignLink replay(long campaignId, String requestId) {
        CampaignLink link = links.byRequest(requestId);
        if (link != null && link.campaignId() != campaignId) {
            throw new ApiException(ErrorCode.CAMPAIGN_CONFLICT);
        }
        return link;
    }

    private void validateText(String value) {
        Assert.isTrue(!value.isBlank() && value.length() <= 64, "Expected 1 to 64 characters");
    }

    private void requireOpen(Campaign campaign) {
        if (campaign.status() == Campaign.Status.BLOCKED || campaign.status() == Campaign.Status.ENDED) {
            throw new ApiException(ErrorCode.CAMPAIGN_CONFLICT);
        }
    }

    private CampaignLink find(String code) {
        CampaignLink link = ShortCodeValidator.isValid(code) ? links.byCode(code) : null;
        if (link == null) {
            throw new ApiException(ErrorCode.SHORT_LINK_NOT_FOUND);
        }
        return link;
    }

    public List<CampaignLink> list(long campaignId) {
        campaigns.find(campaignId);
        return links.list(campaignId);
    }

    public CampaignLink updateTarget(String code, String targetUrl) {
        find(code);
        var updated = client.updateTarget(code, TargetUrlValidator.normalize(targetUrl));
        links.target(code, updated.targetUrl());
        return find(code);
    }

    public CampaignLink updateStatus(String code, ShortLinkStatus status) {
        find(code);
        var updated = client.updateStatus(code, status);
        links.status(code, updated.status());
        return find(code);
    }
}
