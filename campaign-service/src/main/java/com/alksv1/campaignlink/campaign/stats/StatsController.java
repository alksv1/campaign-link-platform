package com.alksv1.campaignlink.campaign.stats;

import com.alksv1.campaignlink.campaign.management.CampaignService;
import com.alksv1.campaignlink.campaign.stats.StatsReadMapper.*;
import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import org.slf4j.MDC;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/campaigns/{campaignId}/stats")
@Transactional(readOnly = true)
public class StatsController {
    public enum Granularity { MINUTE, HOUR }
    public record Summary(long campaignId, long totalClicks, List<Channel> channels) {}
    public record Links(long campaignId, long totalClicks, List<Link> links) {}
    public record Trend(long campaignId, Granularity granularity, LocalDateTime from, LocalDateTime to,
                        long totalClicks, List<Point> points) {}
    public record Breakdown(long campaignId, LocalDateTime from, LocalDateTime to, long totalClicks,
                            List<Device> deviceStats, List<Browser> browserStats) {}

    private final CampaignService campaigns;
    private final StatsReadMapper stats;
    private final Clock clock;

    public StatsController(CampaignService campaigns, StatsReadMapper stats, Clock clock) {
        this.campaigns = campaigns;
        this.stats = stats;
        this.clock = clock;
    }

    @GetMapping
    public ApiResponse<Summary> summary(@PathVariable long campaignId) {
        campaigns.find(campaignId);
        var channels = stats.channels(campaignId);
        long total = channels.stream().mapToLong(Channel::clicks).sum();
        return ApiResponse.ok(new Summary(campaignId, total, channels), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/links")
    public ApiResponse<Links> links(@PathVariable long campaignId) {
        campaigns.find(campaignId);
        var links = stats.links(campaignId);
        long total = links.stream().mapToLong(Link::clicks).sum();
        return ApiResponse.ok(new Links(campaignId, total, links), MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/trend")
    public ApiResponse<Trend> trend(@PathVariable long campaignId,
            @RequestParam(defaultValue = "MINUTE") Granularity granularity,
            @RequestParam(required = false) LocalDateTime from, @RequestParam(required = false) LocalDateTime to,
            @RequestParam(required = false) String channel, @RequestParam(required = false) String shortCode) {
        campaigns.find(campaignId);
        boolean hourly = granularity == Granularity.HOUR;
        Range range = range(campaignId, from, to, channel, shortCode, hourly);
        var points = stats.trend(range, hourly);
        long total = points.stream().mapToLong(Point::clicks).sum();
        return ApiResponse.ok(new Trend(campaignId, granularity, range.from(), range.to(), total, points),
                MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/breakdown")
    public ApiResponse<Breakdown> breakdown(@PathVariable long campaignId,
            @RequestParam(required = false) LocalDateTime from, @RequestParam(required = false) LocalDateTime to,
            @RequestParam(required = false) String channel, @RequestParam(required = false) String shortCode) {
        campaigns.find(campaignId);
        Range range = range(campaignId, from, to, channel, shortCode, true);
        var devices = stats.devices(range);
        long total = devices.stream().mapToLong(Device::clicks).sum();
        return ApiResponse.ok(new Breakdown(campaignId, range.from(), range.to(), total, devices, stats.browsers(range)),
                MDC.get(RequestIdFilter.MDC_KEY));
    }

    private Range range(long id, LocalDateTime from, LocalDateTime to, String channel, String code, boolean extended) {
        LocalDateTime end = to == null ? LocalDateTime.now(clock) : to;
        if (end.getYear() < 1000 || end.getYear() > 9999) {
            throw new IllegalArgumentException("Invalid end time");
        }
        LocalDateTime start = from == null ? end.minusDays(extended ? 7 : 1) : from;
        if (start.getYear() < 1000 || start.isAfter(end)
                || Duration.between(start, end).compareTo(Duration.ofDays(extended ? 90 : 7)) > 0) {
            throw new IllegalArgumentException("Invalid stats time range");
        }
        return new Range(id, start, end, trim(channel), trim(code));
    }

    private String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
