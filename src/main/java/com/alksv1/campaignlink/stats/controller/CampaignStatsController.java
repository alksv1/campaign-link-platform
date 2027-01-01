package com.alksv1.campaignlink.stats.controller;

import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse;
import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse;
import com.alksv1.campaignlink.stats.dto.StatsFilter;
import com.alksv1.campaignlink.stats.dto.TrendGranularity;
import com.alksv1.campaignlink.stats.service.CampaignStatsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;

@Tag(name = "Campaign Stats", description = "点击统计：按活动查询总点击数及各渠道点击分布")
@RestController
@RequestMapping("/api/campaigns")
public class CampaignStatsController {

    private static final String RANGE_DESCRIPTION = """
            时间为应用本地时间（默认 Asia/Shanghai），使用 ISO-8601 格式，范围为 [from, to)。
            to 默认当前时间，from 默认从 to 回溯。明细按点击时间筛选，预聚合数据按分钟起点筛选。
            channel 忽略首尾空格和大小写，空白表示全部渠道。可按 trackingLinkId 筛选短链。
            """;

    private final CampaignStatsService campaignStatsService;

    public CampaignStatsController(CampaignStatsService campaignStatsService) {
        this.campaignStatsService = campaignStatsService;
    }

    @Operation(summary = "查询活动点击统计", description = "按活动 ID 查询总点击数及各渠道点击分布（按点击数降序、渠道名升序）。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignStatsResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "活动 ID 非法（须为正整数）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/{campaignId}/stats")
    public CampaignStatsResponse getCampaignStats(@PathVariable @Positive long campaignId) {
        return campaignStatsService.getCampaignStats(campaignId);
    }

    @Operation(summary = "查询活动点击趋势", description = RANGE_DESCRIPTION + """
            MINUTE 默认回溯 24 小时，最多 7 天。HOUR 默认回溯 7 天，最多 90 天。
            按时间升序返回有点击的分钟或小时桶。
            """)
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CampaignTrendResponse.class))),
            @ApiResponse(responseCode = "400", description = "请求参数非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/{campaignId}/stats/trend")
    public CampaignTrendResponse getTrend(
            @PathVariable @Positive long campaignId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) @Positive Long trackingLinkId,
            @RequestParam(defaultValue = "MINUTE") TrendGranularity granularity
    ) {
        return campaignStatsService.getTrend(new StatsFilter(campaignId, from, to, channel, trackingLinkId), granularity);
    }

    @Operation(summary = "查询活动短链点击统计", description = "返回活动下所有短链（含零点击），按累计点击数降序、短链 ID 升序排列。")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CampaignLinksResponse.class))),
            @ApiResponse(responseCode = "400", description = "请求参数非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/{campaignId}/stats/links")
    public CampaignLinksResponse getLinkStats(@PathVariable @Positive long campaignId) {
        return campaignStatsService.getLinkStats(campaignId);
    }

    @Operation(summary = "查询设备和浏览器点击分布", description = RANGE_DESCRIPTION + """
            默认回溯 7 天，最多 90 天。空值归入 UNKNOWN，按点击数降序、名称升序排列。
            """)
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CampaignBreakdownResponse.class))),
            @ApiResponse(responseCode = "400", description = "请求参数非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE,
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @GetMapping("/{campaignId}/stats/breakdown")
    public CampaignBreakdownResponse getBreakdown(
            @PathVariable @Positive long campaignId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) @Positive Long trackingLinkId
    ) {
        return campaignStatsService.getBreakdown(new StatsFilter(campaignId, from, to, channel, trackingLinkId));
    }
}
