package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.config.AsyncStatsProperties;
import com.alksv1.campaignlink.stats.config.StatsDegradationProperties;
import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse.BrowserClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignBreakdownResponse.DeviceClickStats;
import com.alksv1.campaignlink.stats.dto.CampaignStatsResponse;
import com.alksv1.campaignlink.stats.dto.CampaignTrendResponse.TrendPoint;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.dto.StatsFilter;
import com.alksv1.campaignlink.stats.dto.TrendGranularity;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.CampaignStatsReadMapper;
import com.alksv1.campaignlink.stats.mapper.CampaignStatsReadMapper.DimensionCount;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CampaignStatsServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-06-15T16:30:00Z"), ZoneId.of("Asia/Shanghai"));
    private static final LocalDateTime NOW = LocalDateTime.parse("2026-06-16T00:30:00");
    private static final StatsFilter DEFAULT_FILTER = new StatsFilter(1, null, null, null, null);

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private ClickEventMapper clickEventMapper;

    @Mock
    private ClickStatsMinuteMapper clickStatsMinuteMapper;

    @Mock
    private CampaignStatsReadMapper readMapper;

    private CampaignStatsServiceImpl campaignStatsService;

    @BeforeEach
    void setUp() {
        campaignStatsService = new CampaignStatsServiceImpl(
                campaignMapper,
                clickEventMapper,
                clickStatsMinuteMapper,
                readMapper,
                CLOCK
        );
    }

    @Test
    void checksCampaignBeforeReadingAnyDimensions() {
        assertThatThrownBy(() -> campaignStatsService.getTrend(DEFAULT_FILTER, TrendGranularity.MINUTE))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> campaignStatsService.getLinkStats(1))
                .isInstanceOf(CampaignNotFoundException.class);
        assertThatThrownBy(() -> campaignStatsService.getBreakdown(DEFAULT_FILTER))
                .isInstanceOf(CampaignNotFoundException.class);
        verifyNoInteractions(readMapper);
    }

    @ParameterizedTest
    @CsvSource({"MINUTE,1,7", "HOUR,7,90"})
    void boundsTrendInTheApplicationTimeZone(TrendGranularity granularity, int defaultDays, int maxDays) {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());

        var result = campaignStatsService.getTrend(DEFAULT_FILTER, granularity);

        assertThat(result.granularity()).isEqualTo(granularity);
        assertThat(result.from()).isEqualTo(NOW.minusDays(defaultDays));
        assertThat(result.to()).isEqualTo(NOW);
        assertThat(result.totalClicks()).isZero();
        assertThat(result.points()).isEmpty();
        var limit = new StatsFilter(1, NOW.minusDays(maxDays), null, " ", null);
        assertThat(campaignStatsService.getTrend(limit, granularity).from()).isEqualTo(limit.from());
        var tooWide = new StatsFilter(1, limit.from().minusNanos(1), NOW, null, null);
        assertThatThrownBy(() -> campaignStatsService.getTrend(tooWide, granularity))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void combinesAndOrdersBucketsWithNormalizedFiltersAndAnExplicitEnd() {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        LocalDateTime end = NOW.minusDays(30);
        StatsFilter filter = new StatsFilter(1, null, end, " WeChat ", 2L);
        StatsFilter range = new StatsFilter(1, end.minusDays(1), end, "wechat", 2L);
        TrendPoint first = new TrendPoint(end.minusMinutes(5), 1);
        TrendPoint last = new TrendPoint(end.minusMinutes(1), 2);
        when(readMapper.countEventBuckets(range, false)).thenReturn(List.of(last, first));
        when(readMapper.sumMinuteBuckets(range, false)).thenReturn(List.of(
                new TrendPoint(last.bucketStart(), 4), new TrendPoint(end.minusMinutes(2), 0)));

        var result = campaignStatsService.getTrend(filter, TrendGranularity.MINUTE);

        assertThat(result.points()).containsExactly(first, new TrendPoint(last.bucketStart(), 6));
        assertThat(result.totalClicks()).isEqualTo(7);
        assertThat(result.from()).isEqualTo(range.from());
        assertThat(result.to()).isEqualTo(end);
    }

    @Test
    void normalizesDimensionsAndSortsTiesWithUnknownValues() {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        var range = new StatsFilter(1, NOW.minusDays(7), NOW, null, null);
        when(readMapper.sumByDimensions(range)).thenReturn(List.of(
                new DimensionCount(" mobile ", "Safari", 2),
                new DimensionCount("MOBILE", " safari ", 3),
                new DimensionCount("desktop", "chrome", 5),
                new DimensionCount(null, " ", 1),
                new DimensionCount(" ", null, 2),
                new DimensionCount("ignored", "ignored", 0)));

        var result = campaignStatsService.getBreakdown(DEFAULT_FILTER);

        assertThat(result.from()).isEqualTo(range.from());
        assertThat(result.to()).isEqualTo(NOW);
        assertThat(result.totalClicks()).isEqualTo(13);
        assertThat(result.deviceStats()).containsExactly(new DeviceClickStats("DESKTOP", 5),
                new DeviceClickStats("MOBILE", 5), new DeviceClickStats("UNKNOWN", 3));
        assertThat(result.browserStats()).containsExactly(new BrowserClickStats("CHROME", 5),
                new BrowserClickStats("SAFARI", 5), new BrowserClickStats("UNKNOWN", 3));
    }

    @Test
    void allowsEmptyWindowsAndTreatsBlankChannelAsUnfiltered() {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        var filter = new StatsFilter(1, NOW, NOW, "  ", null);
        var result = campaignStatsService.getBreakdown(filter);
        verify(readMapper).sumByDimensions(new StatsFilter(1, NOW, NOW, null, null));
        assertThat(result.totalClicks()).isZero();
        assertThat(result.deviceStats()).isEmpty();
        assertThat(result.browserStats()).isEmpty();
    }

    @Test
    void rejectsInvalidBreakdownWindowsBeforeQuerying() {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        for (LocalDateTime start : List.of(NOW.plusSeconds(1), NOW.minusDays(91))) {
            var filter = new StatsFilter(1, start, NOW, null, null);
            assertThatThrownBy(() -> campaignStatsService.getBreakdown(filter))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(readMapper);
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
