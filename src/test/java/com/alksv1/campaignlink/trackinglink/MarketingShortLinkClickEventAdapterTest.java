package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.shortlink.event.ShortLinkClickEvent;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.trackinglink.adapter.MarketingShortLinkClickEventAdapter;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MarketingShortLinkClickEventAdapterTest {

    private static final LocalDateTime CLICKED_AT = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

    @Mock
    private TrackingLinkMapper trackingLinkMapper;

    @Mock
    private ClickEventRecorder clickEventRecorder;

    private MarketingShortLinkClickEventAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new MarketingShortLinkClickEventAdapter(trackingLinkMapper, clickEventRecorder);
    }

    @Test
    void servesWarmedMarketingClicksWithZeroDatabaseLookups() {
        adapter.cacheBinding("WarmAd01", 11L, 22L, "douyin");

        adapter.publish(new ShortLinkClickEvent(
                "WarmAd01",
                "MARKETING",
                "11",
                CLICKED_AT,
                "198.51.100.10",
                "DouyinApp/29.0",
                "https://www.douyin.com/video/1"
        ));

        verifyNoInteractions(trackingLinkMapper);
        ArgumentCaptor<ClickEventRecordCommand> captor = ArgumentCaptor.forClass(ClickEventRecordCommand.class);
        verify(clickEventRecorder).record(captor.capture());
        ClickEventRecordCommand command = captor.getValue();
        assertThat(command.campaignId()).isEqualTo(11L);
        assertThat(command.trackingLinkId()).isEqualTo(22L);
        assertThat(command.shortCode()).isEqualTo("WarmAd01");
        assertThat(command.channel()).isEqualTo("douyin");
        assertThat(command.clientIp()).isEqualTo("198.51.100.10");
        assertThat(command.userAgent()).isEqualTo("DouyinApp/29.0");
        assertThat(command.referer()).isEqualTo("https://www.douyin.com/video/1");
        assertThat(command.clickedAt()).isEqualTo(CLICKED_AT);
    }

    @Test
    void fallsBackToDatabaseOnceOnCacheMissThenServesSubsequentClicksFromCache() {
        TrackingLink link = new TrackingLink();
        link.setId(33L);
        link.setCampaignId(15L);
        link.setShortCode("ColdAd01");
        link.setChannel("wechat");
        when(trackingLinkMapper.selectByShortCode("ColdAd01")).thenReturn(link);

        ShortLinkClickEvent event = new ShortLinkClickEvent(
                "ColdAd01", "MARKETING", "15", CLICKED_AT, "198.51.100.20", "MicroMessenger/8.0", null
        );
        adapter.publish(event);
        adapter.publish(event);

        verify(trackingLinkMapper, times(1)).selectByShortCode("ColdAd01");
        verify(clickEventRecorder, times(2)).record(new ClickEventRecordCommand(
                15L, 33L, "ColdAd01", "wechat", null, "MicroMessenger/8.0", "198.51.100.20", CLICKED_AT
        ));
    }

    @Test
    void reloadsBindingWhenBizIdDiffersFromCachedEntry() {
        adapter.cacheBinding("Reuse001", 10L, 100L, "wechat");

        TrackingLink refreshed = new TrackingLink();
        refreshed.setId(200L);
        refreshed.setCampaignId(20L);
        refreshed.setShortCode("Reuse001");
        refreshed.setChannel("douyin");
        when(trackingLinkMapper.selectByShortCode("Reuse001")).thenReturn(refreshed);

        adapter.publish(new ShortLinkClickEvent(
                "Reuse001", "MARKETING", "20", CLICKED_AT, null, null, null
        ));

        verify(trackingLinkMapper).selectByShortCode("Reuse001");
        verify(clickEventRecorder).record(new ClickEventRecordCommand(
                20L, 200L, "Reuse001", "douyin", null, null, null, CLICKED_AT
        ));
    }

    @Test
    void ignoresNonMarketingNullAndUnmappedEventsSafely() {
        adapter.publish(null);
        adapter.publish(new ShortLinkClickEvent("Other001", "CUSTOMER_SERVICE", "99", CLICKED_AT, null, null, null));
        adapter.publish(new ShortLinkClickEvent("   ", "MARKETING", "10", CLICKED_AT, null, null, null));
        verifyNoInteractions(trackingLinkMapper, clickEventRecorder);

        when(trackingLinkMapper.selectByShortCode("Orphan01")).thenReturn(null);
        adapter.publish(new ShortLinkClickEvent("Orphan01", "MARKETING", "10", CLICKED_AT, null, null, null));
        verify(trackingLinkMapper).selectByShortCode("Orphan01");
        verifyNoInteractions(clickEventRecorder);
    }
}
