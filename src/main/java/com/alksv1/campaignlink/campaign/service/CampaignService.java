package com.alksv1.campaignlink.campaign.service;

import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;

import java.util.List;

public interface CampaignService {

    CampaignResponse create(CampaignCreateRequest request);

    CampaignResponse getById(long id);

    List<CampaignResponse> list();

    CampaignResponse update(long id, CampaignUpdateRequest request);
}
