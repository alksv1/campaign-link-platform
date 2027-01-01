package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.service.CampaignStatsService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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

    public CampaignStatsServiceImpl(
            CampaignMapper campaignMapper,
            ClickEventMapper clickEventMapper,
            ClickStatsMinuteMapper clickStatsMinuteMapper
    ) {
        this.campaignMapper = campaignMapper;
        this.clickEventMapper = clickEventMapper;
        this.clickStatsMinuteMapper = clickStatsMinuteMapper;
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignStatsResponse getCampaignStats(long campaignId) {
        if (campaignMapper.selectById(campaignId) == null) {
            throw new CampaignNotFoundException(campaignId);
        }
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
