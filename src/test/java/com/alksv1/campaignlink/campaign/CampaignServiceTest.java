package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.exception.CampaignStateConflictException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.impl.CampaignServiceImpl;
import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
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
    private ShortLinkCoreService shortLinkCoreService;

    private CampaignServiceImpl campaignService;

    @BeforeEach
    void setUp() {
        campaignService = new CampaignServiceImpl(campaignMapper, trackingLinkMapper, shortLinkCoreService, FIXED_CLOCK);
    }

    @Test
    void syncsShortLinksWithWindowAndOverridesWhenUpdateSucceeds() {
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
        LocalDateTime startAt = now.minusDays(1);
        LocalDateTime endAt = now.plusDays(7);
        Campaign persisted = new Campaign();
        persisted.setId(10L);
        persisted.setName("618 大促");
        persisted.setStatus("PAUSED");
        persisted.setSyncVersion(3L);
        persisted.setStartAt(startAt);
        persisted.setEndAt(endAt);
        persisted.setCreatedAt(now);
        persisted.setUpdatedAt(now);

        TrackingLink disabledLink = new TrackingLink();
        disabledLink.setShortCode("Dis00001");
        disabledLink.setStatus("DISABLED");

        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(1);
        when(campaignMapper.selectById(10L)).thenReturn(persisted);
        when(trackingLinkMapper.selectNonActiveShortCodeStatusesByCampaignId(10L))
                .thenReturn(List.of(disabledLink));

        CampaignResponse response = campaignService.update(
                10L,
                new CampaignUpdateRequest("618 大促", "PAUSED", startAt, endAt)
        );

        assertThat(response.id()).isEqualTo(10L);
        assertThat(response.status()).isEqualTo("PAUSED");
        ArgumentCaptor<BatchSyncShortLinkCommand> captor = ArgumentCaptor.forClass(BatchSyncShortLinkCommand.class);
        verify(shortLinkCoreService).batchSyncByBiz(eq("MARKETING"), eq("10"), captor.capture());

        BatchSyncShortLinkCommand synced = captor.getValue();
        assertThat(synced.defaultStatus()).isEqualTo(ShortLinkStatus.DISABLED);
        assertThat(synced.defaultStatusReason()).isEqualTo("CAMPAIGN_PAUSED");
        assertThat(synced.updateValidityWindow()).isTrue();
        assertThat(synced.validFrom()).isEqualTo(startAt);
        assertThat(synced.validUntil()).isEqualTo(endAt);
        assertThat(synced.syncVersion()).isEqualTo(3L);
        assertThat(synced.overrides()).containsExactly(
                new BatchSyncShortLinkCommand.StatusGroupOverride(
                        ShortLinkStatus.DISABLED,
                        "TRACKING_LINK_DISABLED",
                        List.of("Dis00001")
                )
        );
    }

    @Test
    void doesNotSyncShortLinksWhenUpdatedCampaignDoesNotExist() {
        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(0);
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> campaignService.update(
                404L,
                new CampaignUpdateRequest("不存在活动", "PAUSED", null, null)
        )).isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(trackingLinkMapper, shortLinkCoreService);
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

        verifyNoInteractions(trackingLinkMapper, shortLinkCoreService);
    }

    @Test
    void syncsBlockedAndRestoredStatusesWithIndividualDisabledOverridesOnBlockAndUnblock() {
        Campaign blocked = new Campaign();
        blocked.setId(30L);
        blocked.setName("风控活动");
        blocked.setStatus("BLOCKED");
        blocked.setBanVersion(1L);
        blocked.setSyncVersion(4L);
        blocked.setBlockReason("risk-detected");
        blocked.setBlockedAt(FIXED_NOW);
        when(campaignMapper.blockById(30L, "risk-detected", FIXED_NOW)).thenReturn(1);
        when(campaignMapper.selectById(30L)).thenReturn(blocked);

        CampaignResponse blockResp = campaignService.block(30L, new CampaignBlockRequest(" risk-detected "));
        assertThat(blockResp.status()).isEqualTo("BLOCKED");
        assertThat(blockResp.banVersion()).isEqualTo(1L);
        verify(shortLinkCoreService).batchSyncByBiz(
                eq("MARKETING"),
                eq("30"),
                eq(BatchSyncShortLinkCommand.uniform(
                        ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED", false, null, null, 4L, "campaign_blocked"
                ))
        );

        Campaign unblocked = new Campaign();
        unblocked.setId(30L);
        unblocked.setName("风控活动");
        unblocked.setStatus("ACTIVE");
        unblocked.setBanVersion(2L);
        unblocked.setSyncVersion(5L);
        TrackingLink individuallyDisabled = new TrackingLink();
        individuallyDisabled.setShortCode("KeepOff1");
        individuallyDisabled.setStatus("DISABLED");
        when(campaignMapper.unblockById(eq(30L), eq("ACTIVE"), eq(FIXED_NOW))).thenReturn(1);
        when(campaignMapper.selectById(30L)).thenReturn(unblocked);
        when(trackingLinkMapper.selectNonActiveShortCodeStatusesByCampaignId(30L))
                .thenReturn(List.of(individuallyDisabled));

        CampaignResponse unblockResp = campaignService.unblock(30L, new CampaignUnblockRequest("ACTIVE"));
        assertThat(unblockResp.status()).isEqualTo("ACTIVE");
        assertThat(unblockResp.banVersion()).isEqualTo(2L);

        ArgumentCaptor<BatchSyncShortLinkCommand> syncCaptor =
                ArgumentCaptor.forClass(BatchSyncShortLinkCommand.class);
        verify(shortLinkCoreService, times(2)).batchSyncByBiz(eq("MARKETING"), eq("30"), syncCaptor.capture());
        BatchSyncShortLinkCommand unblockCmd = syncCaptor.getAllValues().get(1);
        assertThat(unblockCmd.defaultStatus()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(unblockCmd.defaultStatusReason()).isNull();
        assertThat(unblockCmd.syncVersion()).isEqualTo(5L);
        assertThat(unblockCmd.overrides()).containsExactly(
                new BatchSyncShortLinkCommand.StatusGroupOverride(
                        ShortLinkStatus.DISABLED,
                        "TRACKING_LINK_DISABLED",
                        List.of("KeepOff1")
                )
        );
    }

    @ParameterizedTest
    @CsvSource({
            "Asia/Shanghai, 2026-06-16T00:00:00.123",
            "UTC,           2026-06-15T16:00:00.123"
    })
    void writesBlockAndUnblockTimestampsInClockZoneAtMillisecondPrecision(String zone, LocalDateTime expected) {
        Clock clock = Clock.fixed(Instant.parse("2026-06-15T16:00:00.123987Z"), ZoneId.of(zone));
        CampaignServiceImpl service = new CampaignServiceImpl(campaignMapper, trackingLinkMapper, shortLinkCoreService, clock);
        Campaign campaign = new Campaign();
        campaign.setId(30L);
        campaign.setStatus("PAUSED");
        when(campaignMapper.selectById(30L)).thenReturn(campaign);
        when(campaignMapper.blockById(eq(30L), eq("risk"), any())).thenReturn(1);
        when(campaignMapper.unblockById(eq(30L), eq("PAUSED"), any())).thenReturn(1);
        when(trackingLinkMapper.selectNonActiveShortCodeStatusesByCampaignId(30L)).thenReturn(List.of());

        service.block(30L, new CampaignBlockRequest("risk"));
        service.unblock(30L, new CampaignUnblockRequest(null));

        verify(campaignMapper).blockById(30L, "risk", expected);
        verify(campaignMapper).unblockById(30L, "PAUSED", expected);
    }
}
