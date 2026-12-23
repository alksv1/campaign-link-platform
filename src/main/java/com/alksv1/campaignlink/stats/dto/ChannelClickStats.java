package com.alksv1.campaignlink.stats.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "渠道点击统计项")
public record ChannelClickStats(
        @Schema(description = "投放渠道标识", example = "wechat") String channel,
        @Schema(description = "该渠道累计点击数", example = "64") long clicks
) {
}
