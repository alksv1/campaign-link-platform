package com.alksv1.campaignlink.stats.service;

import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse;
import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse;
import com.alksv1.campaignlink.stats.dto.StatsFilter;
import com.alksv1.campaignlink.stats.dto.TrendGranularity;

public interface CampaignStatsService {

    CampaignStatsResponse getCampaignStats(long campaignId);

    CampaignTrendResponse getTrend(StatsFilter filter, TrendGranularity granularity);

    CampaignLinksResponse getLinkStats(long campaignId);

    CampaignBreakdownResponse getBreakdown(StatsFilter filter);
}
