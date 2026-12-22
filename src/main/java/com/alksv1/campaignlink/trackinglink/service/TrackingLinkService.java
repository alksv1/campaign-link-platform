package com.alksv1.campaignlink.trackinglink.service;

import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;

import java.util.List;

public interface TrackingLinkService {

    TrackingLinkResponse create(long campaignId, TrackingLinkCreateRequest request);

    TrackingLinkResponse getById(long id);

    TrackingLinkResponse getByShortCode(String shortCode);

    List<TrackingLinkResponse> listByCampaignId(long campaignId);
}
