package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse;
import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse.BrowserClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse.DeviceClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse;
import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse.LinkClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse.TrendPoint;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.dto.StatsFilter;
import com.alksv1.campaignlink.stats.dto.TrendGranularity;
import com.alksv1.campaignlink.stats.mapper.CampaignStatsReadMapper;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.CampaignStatsService;
import com.alksv1.campaignlink.stats.support.UserAgentParser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.stream.Stream;

@Service
public class CampaignStatsServiceImpl implements CampaignStatsService {

    private static final Comparator<ChannelClickStats> CHANNEL_STATS_COMPARATOR = Comparator
            .comparingLong(ChannelClickStats::clicks)
            .reversed()
            .thenComparing(ChannelClickStats::channel, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(ChannelClickStats::channel);

    private final CampaignMapper campaignMapper;
    private final ClickEventMapper clickEventMapper;
    private final ClickStatsMinuteMapper clickStatsMinuteMapper;
    private final CampaignStatsReadMapper readMapper;
    private final Clock clock;

    public CampaignStatsServiceImpl(
            CampaignMapper campaignMapper,
            ClickEventMapper clickEventMapper,
            ClickStatsMinuteMapper clickStatsMinuteMapper,
            CampaignStatsReadMapper readMapper,
            Clock clock
    ) {
        this.campaignMapper = campaignMapper;
        this.clickEventMapper = clickEventMapper;
        this.clickStatsMinuteMapper = clickStatsMinuteMapper;
        this.readMapper = readMapper;
        this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignStatsResponse getCampaignStats(long campaignId) {
        requireCampaign(campaignId);
        // 合并历史明细表 click_event 与分钟级预聚合表 click_stats_minute 双源统计，
        // 渠道键按大小写不敏感归并与 MySQL utf8mb4_0900_ai_ci 保持一致。
        long legacyTotalClicks = clickEventMapper.countByCampaignId(campaignId);
        long aggregatedTotalClicks = clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId);
        long totalClicks = Math.addExact(legacyTotalClicks, aggregatedTotalClicks);

        Map<String, MergedChannelCount> mergedByChannel = new LinkedHashMap<>();
        mergeChannelStats(mergedByChannel, clickEventMapper.countGroupByChannel(campaignId));
        mergeChannelStats(mergedByChannel, clickStatsMinuteMapper.sumChannelClicksByCampaignId(campaignId));

        List<ChannelClickStats> channelStats = mergedByChannel.values().stream()
                .map(MergedChannelCount::toChannelClickStats)
                .sorted(CHANNEL_STATS_COMPARATOR)
                .toList();
        return new CampaignStatsResponse(campaignId, totalClicks, channelStats);
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignTrendResponse getTrend(StatsFilter filter, TrendGranularity granularity) {
        requireCampaign(filter.campaignId());
        boolean hourly = granularity == TrendGranularity.HOUR;
        StatsFilter range = hourly ? filter.bounded(clock, 7, 90) : filter.bounded(clock, 1, 7);
        Map<LocalDateTime, Long> buckets = new TreeMap<>();
        Stream.concat(readMapper.countEventBuckets(range, hourly).stream(),
                        readMapper.sumMinuteBuckets(range, hourly).stream())
                .filter(point -> point.clicks() > 0)
                .forEach(point -> buckets.merge(point.bucketStart(), point.clicks(), Math::addExact));
        List<TrendPoint> points = buckets.entrySet().stream()
                .map(entry -> new TrendPoint(entry.getKey(), entry.getValue()))
                .toList();
        long total = points.stream().mapToLong(TrendPoint::clicks).reduce(0, Math::addExact);
        return new CampaignTrendResponse(range.campaignId(), granularity, range.from(), range.to(), total, points);
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignLinksResponse getLinkStats(long campaignId) {
        requireCampaign(campaignId);
        List<LinkClickStats> links = readMapper.selectLinkStats(campaignId);
        long total = links.stream().mapToLong(LinkClickStats::clicks).reduce(0, Math::addExact);
        return new CampaignLinksResponse(campaignId, total, links);
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignBreakdownResponse getBreakdown(StatsFilter filter) {
        requireCampaign(filter.campaignId());
        StatsFilter range = filter.bounded(clock, 7, 90);
        Map<String, Long> devices = new HashMap<>();
        Map<String, Long> browsers = new HashMap<>();
        readMapper.countByUserAgent(range, context -> {
            var row = context.getResultObject();
            var parsed = UserAgentParser.parse(row.userAgent());
            devices.merge(parsed.deviceType(), row.clicks(), Math::addExact);
            browsers.merge(parsed.browserType(), row.clicks(), Math::addExact);
        });
        for (var row : readMapper.sumByDimensions(range)) {
            if (row.clicks() > 0) {
                devices.merge(normalize(row.deviceType()), row.clicks(), Math::addExact);
                browsers.merge(normalize(row.browserType()), row.clicks(), Math::addExact);
            }
        }
        long total = devices.values().stream().reduce(0L, Math::addExact);
        return new CampaignBreakdownResponse(range.campaignId(), range.from(), range.to(), total,
                sortedStats(devices, DeviceClickStats::new), sortedStats(browsers, BrowserClickStats::new));
    }

    private void requireCampaign(long campaignId) {
        if (campaignMapper.selectById(campaignId) == null) {
            throw new CampaignNotFoundException(campaignId);
        }
    }

    private static String normalize(String dimension) {
        return dimension == null || dimension.isBlank()
                ? ClickStatsBucket.UNKNOWN_DIMENSION : dimension.trim().toUpperCase(Locale.ROOT);
    }

    private static <T> List<T> sortedStats(Map<String, Long> counts, BiFunction<String, Long, T> item) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .map(entry -> item.apply(entry.getKey(), entry.getValue()))
                .toList();
    }

    private static void mergeChannelStats(Map<String, MergedChannelCount> target, List<ChannelClickStats> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        for (ChannelClickStats item : source) {
            if (item == null || item.clicks() <= 0 || item.channel() == null) {
                continue;
            }
            String normalizedKey = item.channel().toLowerCase(Locale.ROOT);
            target.compute(normalizedKey, (ignored, existing) -> {
                if (existing == null) {
                    return new MergedChannelCount(item.channel(), item.clicks());
                }
                return new MergedChannelCount(existing.displayChannel(), Math.addExact(existing.clicks(), item.clicks()));
            });
        }
    }

    private record MergedChannelCount(String displayChannel, long clicks) {
        ChannelClickStats toChannelClickStats() {
            return new ChannelClickStats(displayChannel, clicks);
        }
    }
}
