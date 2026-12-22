package com.alksv1.campaignlink.stats.dto;

import java.util.List;

public record CampaignStatsResponse(
        long campaignId,
        long totalClicks,
        List<ChannelClickStats> channelStats
) {
}
