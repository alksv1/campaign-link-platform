package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.event.CampaignRiskControlEvent;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.exception.CampaignStateConflictException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.impl.CampaignServiceImpl;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CampaignServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private TrackingLinkMapper trackingLinkMapper;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private CampaignServiceImpl campaignService;

    @BeforeEach
    void setUp() {
        campaignService = new CampaignServiceImpl(campaignMapper, trackingLinkMapper, eventPublisher, FIXED_CLOCK);
    }

    @Test
    void publishesCampaignUpdatedEventWithShortCodesWhenUpdateSucceeds() {
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
        Campaign persisted = new Campaign();
        persisted.setId(10L);
        persisted.setName("618 大促");
        persisted.setStatus("PAUSED");
        persisted.setCreatedAt(now);
        persisted.setUpdatedAt(now);

        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(1);
        when(campaignMapper.selectById(10L)).thenReturn(persisted);
        when(trackingLinkMapper.selectShortCodesByCampaignId(10L)).thenReturn(List.of("Code0001", "Code0002"));

        CampaignResponse response = campaignService.update(
                10L,
                new CampaignUpdateRequest("618 大促", "PAUSED", null, null)
        );

        assertThat(response.id()).isEqualTo(10L);
        assertThat(response.status()).isEqualTo("PAUSED");
        verify(eventPublisher).publishEvent(new CampaignUpdatedEvent(10L, List.of("Code0001", "Code0002")));
    }

    @Test
    void doesNotPublishEventWhenUpdatedCampaignDoesNotExist() {
        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(0);
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> campaignService.update(
                404L,
                new CampaignUpdateRequest("不存在活动", "PAUSED", null, null)
        )).isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(trackingLinkMapper, eventPublisher);
    }

    @Test
    void rejectsRegularUpdateWhenCampaignIsBlocked() {
        Campaign blocked = new Campaign();
        blocked.setId(20L);
        blocked.setStatus("BLOCKED");
        blocked.setBanVersion(1L);
        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(0);
        when(campaignMapper.selectById(20L)).thenReturn(blocked);

        assertThatThrownBy(() -> campaignService.update(
                20L,
                new CampaignUpdateRequest("覆盖封禁活动", "ACTIVE", null, null)
        )).isInstanceOf(CampaignStateConflictException.class)
                .satisfies(ex -> assertThat(((CampaignStateConflictException) ex).getCode())
                        .isEqualTo(CampaignStateConflictException.CODE_CAMPAIGN_BLOCKED));

        verifyNoInteractions(trackingLinkMapper, eventPublisher);
    }

    @Test
    void publishesRiskControlEventsWithShortCodesOnBlockAndUnblock() {
        Campaign blocked = new Campaign();
        blocked.setId(30L);
        blocked.setName("风控活动");
        blocked.setStatus("BLOCKED");
        blocked.setBanVersion(1L);
        blocked.setBlockReason("risk-detected");
        blocked.setBlockedAt(FIXED_NOW);
        when(campaignMapper.blockById(30L, "risk-detected", FIXED_NOW)).thenReturn(1);
        when(campaignMapper.selectById(30L)).thenReturn(blocked);
        when(trackingLinkMapper.selectShortCodesByCampaignId(30L)).thenReturn(List.of("Risk0001"));

        CampaignResponse blockResp = campaignService.block(30L, new CampaignBlockRequest(" risk-detected "));
        assertThat(blockResp.status()).isEqualTo("BLOCKED");
        assertThat(blockResp.banVersion()).isEqualTo(1L);
        verify(eventPublisher).publishEvent(new CampaignRiskControlEvent(30L, true, List.of("Risk0001")));

        Campaign unblocked = new Campaign();
        unblocked.setId(30L);
        unblocked.setName("风控活动");
        unblocked.setStatus("PAUSED");
        unblocked.setBanVersion(2L);
        when(campaignMapper.unblockById(eq(30L), eq("PAUSED"), eq(FIXED_NOW))).thenReturn(1);
        when(campaignMapper.selectById(30L)).thenReturn(unblocked);

        CampaignResponse unblockResp = campaignService.unblock(30L, new CampaignUnblockRequest(null));
        assertThat(unblockResp.status()).isEqualTo("PAUSED");
        assertThat(unblockResp.banVersion()).isEqualTo(2L);
        verify(eventPublisher).publishEvent(new CampaignRiskControlEvent(30L, false, List.of("Risk0001")));
    }

    @ParameterizedTest
    @CsvSource({
            "Asia/Shanghai, 2026-06-16T00:00:00.123",
            "UTC,           2026-06-15T16:00:00.123"
    })
    void writesBlockAndUnblockTimestampsInClockZoneAtMillisecondPrecision(String zone, LocalDateTime expected) {
        Clock clock = Clock.fixed(Instant.parse("2026-06-15T16:00:00.123987Z"), ZoneId.of(zone));
        CampaignServiceImpl service = new CampaignServiceImpl(campaignMapper, trackingLinkMapper, eventPublisher, clock);
        Campaign campaign = new Campaign();
        campaign.setId(30L);
        when(campaignMapper.selectById(30L)).thenReturn(campaign);
        when(campaignMapper.blockById(eq(30L), eq("risk"), any())).thenReturn(1);
        when(campaignMapper.unblockById(eq(30L), eq("PAUSED"), any())).thenReturn(1);
        when(trackingLinkMapper.selectShortCodesByCampaignId(30L)).thenReturn(List.of());

        service.block(30L, new CampaignBlockRequest("risk"));
        service.unblock(30L, new CampaignUnblockRequest(null));

        verify(campaignMapper).blockById(30L, "risk", expected);
        verify(campaignMapper).unblockById(30L, "PAUSED", expected);
    }
}
