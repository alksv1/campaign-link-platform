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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class CampaignStatsServiceImpl implements CampaignStatsService {

    private static final Comparator<ChannelClickStats> CHANNEL_STATS_COMPARATOR = Comparator
            .comparingLong(ChannelClickStats::clicks)
            .reversed()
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
        // 兼容历史明细表 click_event 与新分钟级预聚合表 click_stats_minute 双源统计，
        // 平滑过渡至异步预聚合链路而不破坏既有对外统计接口契约
        long legacyTotalClicks = clickEventMapper.countByCampaignId(campaignId);
        long aggregatedTotalClicks = clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId);
        long totalClicks = Math.addExact(legacyTotalClicks, aggregatedTotalClicks);

        Map<String, Long> mergedByChannel = new HashMap<>();
        mergeChannelStats(mergedByChannel, clickEventMapper.countGroupByChannel(campaignId));
        mergeChannelStats(mergedByChannel, clickStatsMinuteMapper.sumChannelClicksByCampaignId(campaignId));

        List<ChannelClickStats> channelStats = mergedByChannel.entrySet().stream()
                .map(entry -> new ChannelClickStats(entry.getKey(), entry.getValue()))
                .sorted(CHANNEL_STATS_COMPARATOR)
                .toList();
        return new CampaignStatsResponse(campaignId, totalClicks, channelStats);
    }

    private static void mergeChannelStats(Map<String, Long> target, List<ChannelClickStats> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        for (ChannelClickStats item : source) {
            if (item != null && item.clicks() > 0) {
                target.merge(item.channel(), item.clicks(), Math::addExact);
            }
        }
    }
}
