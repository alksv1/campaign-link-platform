package com.alksv1.campaignlink.stats.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDateTime;
import java.util.List;

@Schema(description = "活动点击趋势")
public record CampaignTrendResponse(
        @Schema(description = "活动 ID") long campaignId,
        @Schema(description = "时间桶粒度") TrendGranularity granularity,
        @Schema(description = "实际查询起点（含）") LocalDateTime from,
        @Schema(description = "实际查询终点（不含）") LocalDateTime to,
        @Schema(description = "查询范围内的总点击数") long totalClicks,
        @Schema(description = "按时间升序排列的非空时间桶") List<TrendPoint> points
) {
    public record TrendPoint(
            @Schema(description = "所在分钟或小时的起点") LocalDateTime bucketStart,
            @Schema(description = "桶内符合查询条件的点击数") long clicks
    ) {
    }
}
