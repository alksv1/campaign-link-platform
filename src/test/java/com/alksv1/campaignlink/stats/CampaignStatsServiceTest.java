package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.service.impl.CampaignStatsServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CampaignStatsServiceTest {

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private ClickEventMapper clickEventMapper;

    @Mock
    private ClickStatsMinuteMapper clickStatsMinuteMapper;

    private CampaignStatsServiceImpl campaignStatsService;

    @BeforeEach
    void setUp() {
        campaignStatsService = new CampaignStatsServiceImpl(
                campaignMapper,
                clickEventMapper,
                clickStatsMinuteMapper
        );
    }

    @Test
    void throwsCampaignNotFoundWhenCampaignDoesNotExist() {
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> campaignStatsService.getCampaignStats(404L))
                .isInstanceOf(CampaignNotFoundException.class);
        verifyNoInteractions(clickEventMapper, clickStatsMinuteMapper);
    }

    @Test
    void mergesLegacyClickEventsAndMinuteAggregatedStatsWithStableOrdering() {
        Campaign campaign = new Campaign();
        campaign.setId(10L);
        when(campaignMapper.selectById(10L)).thenReturn(campaign);
        when(clickEventMapper.countByCampaignId(10L)).thenReturn(7L);
        when(clickEventMapper.countGroupByChannel(10L)).thenReturn(List.of(
                new ChannelClickStats("wechat", 4L),
                new ChannelClickStats("weibo", 3L)
        ));
        when(clickStatsMinuteMapper.sumTotalClicksByCampaignId(10L)).thenReturn(11L);
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(10L)).thenReturn(List.of(
                new ChannelClickStats("douyin", 5L),
                new ChannelClickStats("wechat", 3L),
                new ChannelClickStats("bilibili", 3L)
        ));

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(10L);

        assertThat(response.campaignId()).isEqualTo(10L);
        assertThat(response.totalClicks()).isEqualTo(18L);
        assertThat(response.channelStats()).containsExactly(
                new ChannelClickStats("wechat", 7L),
                new ChannelClickStats("douyin", 5L),
                new ChannelClickStats("bilibili", 3L),
                new ChannelClickStats("weibo", 3L)
        );
    }

    @Test
    void returnsZeroAndEmptyListWhenBothSourcesHaveNoClicks() {
        Campaign campaign = new Campaign();
        campaign.setId(20L);
        when(campaignMapper.selectById(20L)).thenReturn(campaign);
        when(clickEventMapper.countByCampaignId(20L)).thenReturn(0L);
        when(clickEventMapper.countGroupByChannel(20L)).thenReturn(List.of());
        when(clickStatsMinuteMapper.sumTotalClicksByCampaignId(20L)).thenReturn(0L);
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(20L)).thenReturn(null);

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(20L);

        assertThat(response.campaignId()).isEqualTo(20L);
        assertThat(response.totalClicks()).isZero();
        assertThat(response.channelStats()).isEmpty();
    }

    @Test
    void ignoresNullAndNonPositiveChannelEntriesDuringMerge() {
        Campaign campaign = new Campaign();
        campaign.setId(30L);
        when(campaignMapper.selectById(30L)).thenReturn(campaign);
        when(clickEventMapper.countByCampaignId(30L)).thenReturn(0L);
        when(clickEventMapper.countGroupByChannel(30L)).thenReturn(List.of());
        when(clickStatsMinuteMapper.sumTotalClicksByCampaignId(30L)).thenReturn(4L);
        List<ChannelClickStats> statsWithNoise = new java.util.ArrayList<>();
        statsWithNoise.add(null);
        statsWithNoise.add(new ChannelClickStats("zero_channel", 0L));
        statsWithNoise.add(new ChannelClickStats("wechat", 4L));
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(30L)).thenReturn(statsWithNoise);

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(30L);

        assertThat(response.totalClicks()).isEqualTo(4L);
        assertThat(response.channelStats()).containsExactly(new ChannelClickStats("wechat", 4L));
    }
}
