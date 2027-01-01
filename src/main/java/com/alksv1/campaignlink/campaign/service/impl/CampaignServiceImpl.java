package com.alksv1.campaignlink.campaign.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.event.CampaignRiskControlEvent;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.exception.CampaignStateConflictException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.common.dto.PageResponse;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

@Service
public class CampaignServiceImpl implements CampaignService {

    public static final int MAX_PAGE_SIZE = 100;

    private static final String STATUS_BLOCKED = "BLOCKED";
    private static final String STATUS_PAUSED = "PAUSED";

    private final CampaignMapper mapper;
    private final TrackingLinkMapper trackingLinkMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final Clock clock;

    public CampaignServiceImpl(
            CampaignMapper mapper,
            TrackingLinkMapper trackingLinkMapper,
            ApplicationEventPublisher eventPublisher,
            Clock clock
    ) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.trackingLinkMapper = Objects.requireNonNull(trackingLinkMapper, "trackingLinkMapper must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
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
        CampaignResponse updated = CampaignResponse.from(current);
        List<String> shortCodes = trackingLinkMapper.selectShortCodesByCampaignId(updated.id());
        // 在当前事务内查出受影响短码并随事件发布，交由 AFTER_COMMIT 监听器无 DB 查询地批量失效缓存。
        eventPublisher.publishEvent(new CampaignUpdatedEvent(updated.id(), shortCodes));
        return updated;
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
        List<String> shortCodes = trackingLinkMapper.selectShortCodesByCampaignId(blocked.getId());
        eventPublisher.publishEvent(new CampaignRiskControlEvent(blocked.getId(), true, shortCodes));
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
        List<String> shortCodes = trackingLinkMapper.selectShortCodesByCampaignId(current.getId());
        eventPublisher.publishEvent(new CampaignRiskControlEvent(current.getId(), false, shortCodes));
        return CampaignResponse.from(current);
    }
}
