package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;

public interface CampaignStatsService {

    CampaignStatsResponse getCampaignStats(long campaignId);
}
