package com.alksv1.campaignlink.campaign.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.exception.CampaignStateConflictException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.common.dto.PageResponse;
import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.support.MarketingShortLinkStateResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class CampaignServiceImpl implements CampaignService {

    public static final int MAX_PAGE_SIZE = 100;

    private static final String STATUS_BLOCKED = "BLOCKED";
    private static final String STATUS_PAUSED = "PAUSED";

    private final CampaignMapper mapper;
    private final TrackingLinkMapper trackingLinkMapper;
    private final ShortLinkCoreService shortLinkCoreService;
    private final Clock clock;

    public CampaignServiceImpl(
            CampaignMapper mapper,
            TrackingLinkMapper trackingLinkMapper,
            ShortLinkCoreService shortLinkCoreService,
            Clock clock
    ) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.trackingLinkMapper = Objects.requireNonNull(trackingLinkMapper, "trackingLinkMapper must not be null");
        this.shortLinkCoreService = Objects.requireNonNull(
                shortLinkCoreService,
                "shortLinkCoreService must not be null"
        );
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    @Transactional
    public CampaignResponse create(CampaignCreateRequest request) {
        Campaign campaign = new Campaign();
        campaign.setName(request.name());
        campaign.setStatus(request.status());
        campaign.setStartAt(request.startAt());
        campaign.setEndAt(request.endAt());
        mapper.insert(campaign);
        return getById(campaign.getId());
    }

    @Override
    public CampaignResponse getById(long id) {
        Campaign campaign = mapper.selectById(id);
        if (campaign == null) {
            throw new CampaignNotFoundException(id);
        }
        return CampaignResponse.from(campaign);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<CampaignResponse> list(int page, int size, String status) {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        long total = mapper.countByStatus(status);
        long offset = (long) (page - 1) * size;
        if (total == 0 || offset >= total) {
            return PageResponse.of(List.of(), page, size, total);
        }
        List<CampaignResponse> items = mapper.selectPage(status, size, Math.toIntExact(offset)).stream()
                .map(CampaignResponse::from)
                .toList();
        return PageResponse.of(items, page, size, total);
    }

    @Override
    @Transactional
    public CampaignResponse update(long id, CampaignUpdateRequest request) {
        Campaign campaign = new Campaign();
        campaign.setId(id);
        campaign.setName(request.name());
        campaign.setStatus(request.status());
        campaign.setStartAt(request.startAt());
        campaign.setEndAt(request.endAt());
        int updatedRows = mapper.updateById(campaign);
        Campaign current = mapper.selectById(id);
        if (current == null) {
            throw new CampaignNotFoundException(id);
        }
        if (updatedRows == 0 && STATUS_BLOCKED.equals(current.getStatus())) {
            throw CampaignStateConflictException.campaignBlocked(id);
        }
        shortLinkCoreService.batchSyncByBiz(
                MarketingShortLinkStateResolver.MARKETING_BIZ_TYPE,
                String.valueOf(current.getId()),
                buildCampaignSyncCommand(current, true, "campaign_updated")
        );
        return CampaignResponse.from(current);
    }

    @Override
    @Transactional
    public CampaignResponse block(long id, CampaignBlockRequest request) {
        String trimmedReason = request.reason().trim();
        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        int updatedRows = mapper.blockById(id, trimmedReason, now);
        if (updatedRows == 0) {
            throw new CampaignNotFoundException(id);
        }
        Campaign blocked = mapper.selectById(id);
        if (blocked == null) {
            throw new CampaignNotFoundException(id);
        }
        shortLinkCoreService.batchSyncByBiz(
                MarketingShortLinkStateResolver.MARKETING_BIZ_TYPE,
                String.valueOf(blocked.getId()),
                BatchSyncShortLinkCommand.uniform(
                        ShortLinkStatus.BLOCKED,
                        "CAMPAIGN_BLOCKED",
                        false,
                        null,
                        null,
                        blocked.getSyncVersion(),
                        "campaign_blocked"
                )
        );
        return CampaignResponse.from(blocked);
    }

    @Override
    @Transactional
    public CampaignResponse unblock(long id, CampaignUnblockRequest request) {
        String targetStatus = request == null ? STATUS_PAUSED : request.resolvedTargetStatus();
        LocalDateTime now = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS);
        int updatedRows = mapper.unblockById(id, targetStatus, now);
        Campaign current = mapper.selectById(id);
        if (current == null) {
            throw new CampaignNotFoundException(id);
        }
        if (updatedRows == 0) {
            throw CampaignStateConflictException.campaignNotBlocked(id, current.getStatus());
        }
        shortLinkCoreService.batchSyncByBiz(
                MarketingShortLinkStateResolver.MARKETING_BIZ_TYPE,
                String.valueOf(current.getId()),
                buildCampaignSyncCommand(current, false, "campaign_unblocked")
        );
        return CampaignResponse.from(current);
    }

    private BatchSyncShortLinkCommand buildCampaignSyncCommand(
            Campaign campaign,
            boolean updateValidityWindow,
            String trigger
    ) {
        MarketingShortLinkStateResolver.ResolvedState defaultState =
                MarketingShortLinkStateResolver.resolveForActiveLink(campaign.getStatus());
        List<TrackingLink> nonActiveLinks = trackingLinkMapper.selectNonActiveShortCodeStatusesByCampaignId(
                campaign.getId()
        );
        Map<String, List<String>> overridesByReason = new LinkedHashMap<>();
        if (nonActiveLinks != null) {
            for (TrackingLink link : nonActiveLinks) {
                if (link == null || link.getShortCode() == null || link.getShortCode().isBlank()) {
                    continue;
                }
                String reason = MarketingShortLinkStateResolver.linkStatusReason(link.getStatus());
                overridesByReason.computeIfAbsent(reason, ignored -> new ArrayList<>()).add(link.getShortCode());
            }
        }
        List<BatchSyncShortLinkCommand.StatusGroupOverride> overrides = overridesByReason.entrySet().stream()
                .map(entry -> new BatchSyncShortLinkCommand.StatusGroupOverride(
                        ShortLinkStatus.DISABLED,
                        entry.getKey(),
                        entry.getValue()
                ))
                .toList();
        return new BatchSyncShortLinkCommand(
                defaultState.status(),
                defaultState.statusReason(),
                overrides,
                updateValidityWindow,
                campaign.getStartAt(),
                campaign.getEndAt(),
                campaign.getSyncVersion(),
                trigger
        );
    }
}
