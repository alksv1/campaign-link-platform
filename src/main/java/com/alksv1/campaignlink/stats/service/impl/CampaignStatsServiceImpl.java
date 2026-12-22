package com.alksv1.campaignlink.stats.service.impl;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.service.CampaignStatsService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CampaignStatsServiceImpl implements CampaignStatsService {

    private final CampaignMapper campaignMapper;
    private final ClickEventMapper clickEventMapper;

    public CampaignStatsServiceImpl(CampaignMapper campaignMapper, ClickEventMapper clickEventMapper) {
        this.campaignMapper = campaignMapper;
        this.clickEventMapper = clickEventMapper;
    }

    @Override
    @Transactional(readOnly = true)
    public CampaignStatsResponse getCampaignStats(long campaignId) {
        if (campaignMapper.selectById(campaignId) == null) {
            throw new CampaignNotFoundException(campaignId);
        }
        long totalClicks = clickEventMapper.countByCampaignId(campaignId);
        List<ChannelClickStats> channelStats = clickEventMapper.countGroupByChannel(campaignId);
        return new CampaignStatsResponse(campaignId, totalClicks, channelStats);
    }
}
