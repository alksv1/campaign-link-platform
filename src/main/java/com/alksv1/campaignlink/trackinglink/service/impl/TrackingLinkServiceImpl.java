package com.alksv1.campaignlink.trackinglink.service.impl;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.common.dto.PageResponse;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.shortlink.validation.TargetUrlNormalizer;
import com.alksv1.campaignlink.trackinglink.adapter.MarketingShortLinkClickEventAdapter;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

@Service
public class TrackingLinkServiceImpl implements TrackingLinkService {

    public static final int MAX_PAGE_SIZE = 100;

    private final TrackingLinkMapper trackingLinkMapper;
    private final CampaignMapper campaignMapper;
    private final ShortLinkCoreService shortLinkCoreService;
    private final MarketingShortLinkClickEventAdapter clickEventAdapter;

    public TrackingLinkServiceImpl(
            TrackingLinkMapper trackingLinkMapper,
            CampaignMapper campaignMapper,
            ShortLinkCoreService shortLinkCoreService,
            MarketingShortLinkClickEventAdapter clickEventAdapter
    ) {
        this.trackingLinkMapper = Objects.requireNonNull(trackingLinkMapper, "trackingLinkMapper must not be null");
        this.campaignMapper = Objects.requireNonNull(campaignMapper, "campaignMapper must not be null");
        this.shortLinkCoreService = Objects.requireNonNull(
                shortLinkCoreService,
                "shortLinkCoreService must not be null"
        );
        this.clickEventAdapter = Objects.requireNonNull(clickEventAdapter, "clickEventAdapter must not be null");
    }

    @Override
    @Transactional
    public TrackingLinkResponse create(long campaignId, TrackingLinkCreateRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("创建短链请求不能为空");
        }
        String normalizedTargetUrl = TargetUrlNormalizer.normalize(request.targetUrl());
        Campaign campaign = campaignMapper.selectById(campaignId);
        if (campaign == null) {
            throw new CampaignNotFoundException(campaignId);
        }

        MarketingShortLinkStateResolver.ResolvedState initialState =
                MarketingShortLinkStateResolver.resolve(campaign.getStatus(), request.status());
        ShortLink createdShortLink = shortLinkCoreService.createShortLink(new CreateShortLinkCommand(
                normalizedTargetUrl,
                initialState.status(),
                initialState.statusReason(),
                campaign.getStartAt(),
                campaign.getEndAt(),
                CreateShortLinkCommand.DEFAULT_APP_ID,
                MarketingShortLinkStateResolver.MARKETING_BIZ_TYPE,
                String.valueOf(campaignId),
                campaign.getSyncVersion()
        ));

        TrackingLink trackingLink = new TrackingLink();
        trackingLink.setCampaignId(campaignId);
        trackingLink.setChannel(request.channel());
        trackingLink.setShortCode(createdShortLink.getShortCode());
        trackingLink.setTargetUrl(normalizedTargetUrl);
        trackingLink.setStatus(request.status());
        trackingLinkMapper.insert(trackingLink);
        TrackingLink saved = trackingLinkMapper.selectById(trackingLink.getId());

        clickEventAdapter.cacheBinding(
                saved.getShortCode(),
                saved.getCampaignId(),
                saved.getId(),
                saved.getChannel()
        );
        return TrackingLinkResponse.from(saved);
    }

    @Override
    public TrackingLinkResponse getById(long id) {
        TrackingLink trackingLink = trackingLinkMapper.selectById(id);
        if (trackingLink == null) {
            throw new TrackingLinkNotFoundException(id);
        }
        return TrackingLinkResponse.from(trackingLink);
    }

    @Override
    public TrackingLinkResponse getByShortCode(String shortCode) {
        TrackingLink trackingLink = trackingLinkMapper.selectByShortCode(shortCode);
        if (trackingLink == null || !Objects.equals(shortCode, trackingLink.getShortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }
        return TrackingLinkResponse.from(trackingLink);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<TrackingLinkResponse> listByCampaignId(long campaignId, int page, int size) {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        if (campaignMapper.selectById(campaignId) == null) {
            throw new CampaignNotFoundException(campaignId);
        }
        long total = trackingLinkMapper.countByCampaignId(campaignId);
        long offset = (long) (page - 1) * size;
        if (total == 0 || offset >= total) {
            return PageResponse.of(List.of(), page, size, total);
        }
        List<TrackingLinkResponse> items = trackingLinkMapper.selectPageByCampaignId(campaignId, size, Math.toIntExact(offset)).stream()
                .map(TrackingLinkResponse::from)
                .toList();
        return PageResponse.of(items, page, size, total);
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> listShortCodesByCampaignId(long campaignId) {
        return trackingLinkMapper.selectShortCodesByCampaignId(campaignId);
    }

    @Override
    @Transactional
    public TrackingLinkResponse updateStatus(long id, TrackingLinkStatusUpdateRequest request) {
        trackingLinkMapper.updateStatusById(id, request.status());
        TrackingLink updated = trackingLinkMapper.selectById(id);
        if (updated == null) {
            throw new TrackingLinkNotFoundException(id);
        }
        Campaign campaign = campaignMapper.selectById(updated.getCampaignId());
        String campaignStatus = campaign != null ? campaign.getStatus() : null;
        MarketingShortLinkStateResolver.ResolvedState resolved =
                MarketingShortLinkStateResolver.resolve(campaignStatus, updated.getStatus());
        shortLinkCoreService.updateStatus(updated.getShortCode(), resolved.status(), resolved.statusReason());
        return TrackingLinkResponse.from(updated);
    }
}
