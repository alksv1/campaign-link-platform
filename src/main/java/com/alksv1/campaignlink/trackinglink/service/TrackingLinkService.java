package com.alksv1.campaignlink.trackinglink.service;

import com.alksv1.campaignlink.common.dto.PageResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;

import java.util.List;

public interface TrackingLinkService {

    TrackingLinkResponse create(long campaignId, TrackingLinkCreateRequest request);

    TrackingLinkResponse getById(long id);

    TrackingLinkResponse getByShortCode(String shortCode);

    PageResponse<TrackingLinkResponse> listByCampaignId(long campaignId, int page, int size);

    List<String> listShortCodesByCampaignId(long campaignId);

    TrackingLinkResponse updateStatus(long id, TrackingLinkStatusUpdateRequest request);
}
