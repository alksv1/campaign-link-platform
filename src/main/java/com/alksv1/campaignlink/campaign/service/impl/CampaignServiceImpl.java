package com.alksv1.campaignlink.campaign.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CampaignServiceImpl implements CampaignService {

    private final CampaignMapper mapper;

    public CampaignServiceImpl(CampaignMapper mapper) {
        this.mapper = mapper;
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
    public List<CampaignResponse> list() {
        return mapper.selectAll().stream().map(CampaignResponse::from).toList();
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
        return getById(id);
    }
}
