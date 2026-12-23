package com.alksv1.campaignlink.campaign.service;

import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.common.dto.PageResponse;

public interface CampaignService {

    CampaignResponse create(CampaignCreateRequest request);

    CampaignResponse getById(long id);

    PageResponse<CampaignResponse> list(int page, int size, String status);

    CampaignResponse update(long id, CampaignUpdateRequest request);
}
