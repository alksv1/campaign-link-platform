package com.alksv1.campaignlink.stats.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;

@Schema(description = "活动设备与浏览器点击分布")
public record CampaignBreakdownResponse(
        @Schema(description = "活动 ID") long campaignId,
        @Schema(description = "实际查询起点（含）") LocalDateTime from,
        @Schema(description = "实际查询终点（不含）") LocalDateTime to,
        @Schema(description = "查询范围内的总点击数") long totalClicks,
        @Schema(description = "按设备类型统计") List<DeviceClickStats> deviceStats,
        @Schema(description = "按浏览器类型统计") List<BrowserClickStats> browserStats
) {
    public record DeviceClickStats(
            @Schema(description = "设备类型") String deviceType,
            @Schema(description = "点击数") long clicks
    ) {
    }

    public record BrowserClickStats(
            @Schema(description = "浏览器类型") String browserType,
            @Schema(description = "点击数") long clicks
    ) {
    }
}
