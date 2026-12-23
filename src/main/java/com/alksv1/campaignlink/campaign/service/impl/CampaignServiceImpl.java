package com.alksv1.campaignlink.campaign.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.common.dto.PageResponse;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CampaignServiceImpl implements CampaignService {

    public static final int MAX_PAGE_SIZE = 100;

    private final CampaignMapper mapper;
    private final ApplicationEventPublisher eventPublisher;

    public CampaignServiceImpl(CampaignMapper mapper, ApplicationEventPublisher eventPublisher) {
        this.mapper = mapper;
        this.eventPublisher = eventPublisher;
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
        mapper.updateById(campaign);
        CampaignResponse updated = getById(id);
        // 通过领域事件解耦缓存失效，并交由 AFTER_COMMIT 监听器在数据库事务提交后批量删除该活动名下的路由缓存。
        eventPublisher.publishEvent(new CampaignUpdatedEvent(updated.id()));
        return updated;
    }
}
