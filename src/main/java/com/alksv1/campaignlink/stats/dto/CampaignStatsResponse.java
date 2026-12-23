package com.alksv1.campaignlink.stats.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "活动点击统计响应")
public record CampaignStatsResponse(
        @Schema(description = "活动 ID", example = "1") long campaignId,
        @Schema(description = "活动总点击数", example = "128") long totalClicks,
        @Schema(description = "各渠道点击分布列表（按点击数降序、渠道名升序）") List<ChannelClickStats> channelStats
) {
}
