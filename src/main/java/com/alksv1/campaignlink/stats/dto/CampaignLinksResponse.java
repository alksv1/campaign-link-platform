package com.alksv1.campaignlink.stats.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "活动短链点击统计")
public record CampaignLinksResponse(
        @Schema(description = "活动 ID") long campaignId,
        @Schema(description = "活动总点击数") long totalClicks,
        @Schema(description = "所有活动短链，按点击数降序、短链 ID 升序排列") List<LinkClickStats> links
) {
    public record LinkClickStats(
            @Schema(description = "短链 ID") long trackingLinkId,
            @Schema(description = "短码") String shortCode,
            @Schema(description = "投放渠道") String channel,
            @Schema(description = "目标地址") String targetUrl,
            @Schema(description = "短链当前状态") String status,
            @Schema(description = "累计点击数") long clicks
    ) {
    }
}
