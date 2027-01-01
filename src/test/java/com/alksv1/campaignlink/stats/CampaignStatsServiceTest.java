package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.impl.AsyncAggregatingClickEventRecorder;
import com.alksv1.campaignlink.stats.service.impl.CampaignStatsServiceImpl;
import com.alksv1.campaignlink.stats.service.impl.DatabaseClickEventRecorder;
import com.alksv1.campaignlink.stats.support.StatsDegradationController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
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
        List<ChannelClickStats> statsWithNoise = new ArrayList<>();
        statsWithNoise.add(null);
        statsWithNoise.add(new ChannelClickStats("zero_channel", 0L));
        statsWithNoise.add(new ChannelClickStats("wechat", 4L));
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(30L)).thenReturn(statsWithNoise);

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(30L);

        assertThat(response.totalClicks()).isEqualTo(4L);
        assertThat(response.channelStats()).containsExactly(new ChannelClickStats("wechat", 4L));
    }

    @Test
    void mergesCaseDifferentChannelsAcrossLegacyAndMinuteTablesIntoSingleRow() {
        Campaign campaign = new Campaign();
        campaign.setId(35L);
        when(campaignMapper.selectById(35L)).thenReturn(campaign);
        when(clickEventMapper.countByCampaignId(35L)).thenReturn(6L);
        when(clickEventMapper.countGroupByChannel(35L)).thenReturn(List.of(
                new ChannelClickStats("WeChat", 4L),
                new ChannelClickStats("DOUYIN", 2L)
        ));
        when(clickStatsMinuteMapper.sumTotalClicksByCampaignId(35L)).thenReturn(8L);
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(35L)).thenReturn(List.of(
                new ChannelClickStats("wechat", 3L),
                new ChannelClickStats("douyin", 5L)
        ));

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(35L);

        assertThat(response.campaignId()).isEqualTo(35L);
        assertThat(response.totalClicks()).isEqualTo(14L);
        assertThat(response.channelStats()).containsExactly(
                new ChannelClickStats("DOUYIN", 7L),
                new ChannelClickStats("WeChat", 7L)
        );
    }

    @Test
    void mergesSyncAndAsyncRecordedWhitespacePaddedChannelsIntoSingleRow() {
        long campaignId = 40L;
        Campaign campaign = new Campaign();
        campaign.setId(campaignId);
        when(campaignMapper.selectById(campaignId)).thenReturn(campaign);

        List<ClickEvent> syncRecordedEvents = new ArrayList<>();
        when(clickEventMapper.insert(any(ClickEvent.class))).thenAnswer(invocation -> {
            syncRecordedEvents.add(invocation.getArgument(0));
            return 1;
        });

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        DatabaseClickEventRecorder syncRecorder = new DatabaseClickEventRecorder(clickEventMapper, meterRegistry);
        syncRecorder.record(new ClickEventRecordCommand(campaignId, 100L, "Sync0001", " wechat", null, null, null));
        syncRecorder.record(new ClickEventRecordCommand(campaignId, 100L, "Sync0002", "wechat ", null, null, null));
        syncRecorder.record(new ClickEventRecordCommand(campaignId, 100L, "Sync0003", "  wechat  ", null, null, null));

        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-15T04:12:47Z"), ZoneOffset.UTC);
        List<ClickStatsBatch> asyncDispatchedBatches = new CopyOnWriteArrayList<>();
        AsyncStatsProperties asyncProps = new AsyncStatsProperties(
                true, 64, Duration.ofSeconds(30), 100, 100, Duration.ofSeconds(2)
        );
        StatsDegradationController degradationController = new StatsDegradationController(
                StatsDegradationProperties.defaults(), meterRegistry, fixedClock
        );
        try (AsyncAggregatingClickEventRecorder asyncRecorder = new AsyncAggregatingClickEventRecorder(
                asyncProps, asyncDispatchedBatches::add, degradationController, meterRegistry, fixedClock
        )) {
            asyncRecorder.start();
            asyncRecorder.record(new ClickEventRecordCommand(campaignId, 100L, "Asyn0001", " wechat", null, null, null));
            asyncRecorder.record(new ClickEventRecordCommand(campaignId, 100L, "Asyn0002", "wechat", null, null, null));
            asyncRecorder.flushNow();
        }

        List<ChannelClickStats> syncChannelStats = syncRecordedEvents.stream()
                .collect(Collectors.groupingBy(ClickEvent::getChannel, Collectors.counting()))
                .entrySet().stream()
                .map(entry -> new ChannelClickStats(entry.getKey(), entry.getValue()))
                .toList();
        List<ChannelClickStats> asyncChannelStats = asyncDispatchedBatches.stream()
                .flatMap(batch -> batch.buckets().stream())
                .collect(Collectors.groupingBy(ClickStatsBucket::channel, Collectors.summingLong(ClickStatsBucket::clickCount)))
                .entrySet().stream()
                .map(entry -> new ChannelClickStats(entry.getKey(), entry.getValue()))
                .toList();

        when(clickEventMapper.countByCampaignId(campaignId)).thenReturn((long) syncRecordedEvents.size());
        when(clickEventMapper.countGroupByChannel(campaignId)).thenReturn(syncChannelStats);
        when(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).thenReturn(2L);
        when(clickStatsMinuteMapper.sumChannelClicksByCampaignId(campaignId)).thenReturn(asyncChannelStats);

        CampaignStatsResponse response = campaignStatsService.getCampaignStats(campaignId);

        assertThat(response.campaignId()).isEqualTo(campaignId);
        assertThat(response.totalClicks()).isEqualTo(5L);
        assertThat(response.channelStats()).containsExactly(new ChannelClickStats("wechat", 5L));
    }
}
