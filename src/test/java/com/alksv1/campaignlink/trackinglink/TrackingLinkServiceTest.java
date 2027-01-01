package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import com.alksv1.campaignlink.trackinglink.adapter.MarketingShortLinkClickEventAdapter;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.impl.TrackingLinkServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TrackingLinkServiceTest {

    @Mock
    private TrackingLinkMapper trackingLinkMapper;

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private ShortLinkCoreService shortLinkCoreService;

    @Mock
    private MarketingShortLinkClickEventAdapter clickEventAdapter;

    private TrackingLinkServiceImpl trackingLinkService;

    @BeforeEach
    void setUp() {
        trackingLinkService = new TrackingLinkServiceImpl(
                trackingLinkMapper,
                campaignMapper,
                shortLinkCoreService,
                clickEventAdapter
        );
    }

    @Test
    void syncsEffectiveShortLinkStatusWhenUpdateStatusSucceeds() {
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
        TrackingLink persisted = new TrackingLink();
        persisted.setId(20L);
        persisted.setCampaignId(10L);
        persisted.setChannel("douyin");
        persisted.setShortCode("DyCode01");
        persisted.setTargetUrl("https://example.com/landing");
        persisted.setStatus("DISABLED");
        persisted.setCreatedAt(now);
        persisted.setUpdatedAt(now);

        Campaign activeCampaign = new Campaign();
        activeCampaign.setId(10L);
        activeCampaign.setStatus("ACTIVE");

        when(trackingLinkMapper.updateStatusById(20L, "DISABLED")).thenReturn(1);
        when(trackingLinkMapper.selectById(20L)).thenReturn(persisted);
        when(campaignMapper.selectById(10L)).thenReturn(activeCampaign);

        TrackingLinkResponse response = trackingLinkService.updateStatus(
                20L,
                new TrackingLinkStatusUpdateRequest("DISABLED")
        );

        assertThat(response.id()).isEqualTo(20L);
        assertThat(response.status()).isEqualTo("DISABLED");
        verify(shortLinkCoreService).updateStatus("DyCode01", ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED");
    }

    @Test
    void keepsShortLinkBlockedWhenUpdatingLinkStatusUnderBlockedCampaign() {
        TrackingLink persisted = createTrackingLink("BlkLnk01");
        Campaign blockedCampaign = new Campaign();
        blockedCampaign.setId(10L);
        blockedCampaign.setStatus("BLOCKED");

        when(trackingLinkMapper.updateStatusById(20L, "ACTIVE")).thenReturn(1);
        when(trackingLinkMapper.selectById(20L)).thenReturn(persisted);
        when(campaignMapper.selectById(10L)).thenReturn(blockedCampaign);

        trackingLinkService.updateStatus(20L, new TrackingLinkStatusUpdateRequest("ACTIVE"));

        verify(shortLinkCoreService).updateStatus("BlkLnk01", ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED");
    }

    @Test
    void doesNotSyncShortLinkWhenUpdatedTrackingLinkDoesNotExist() {
        when(trackingLinkMapper.updateStatusById(404L, "DISABLED")).thenReturn(0);
        when(trackingLinkMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> trackingLinkService.updateStatus(
                404L,
                new TrackingLinkStatusUpdateRequest("DISABLED")
        )).isInstanceOf(TrackingLinkNotFoundException.class);

        verifyNoInteractions(campaignMapper, shortLinkCoreService);
    }

    @Test
    void listsShortCodesByCampaignIdDirectlyWithoutCallingCampaignMapper() {
        when(trackingLinkMapper.selectShortCodesByCampaignId(10L))
                .thenReturn(List.of("Code0001", "Code0002"));

        List<String> shortCodes = trackingLinkService.listShortCodesByCampaignId(10L);

        assertThat(shortCodes).containsExactly("Code0001", "Code0002");
        verify(trackingLinkMapper).selectShortCodesByCampaignId(10L);
        verifyNoInteractions(campaignMapper, shortLinkCoreService);
    }

    @Test
    void createsCoreShortLinkNormalizingUrlPersistsBindingAndWarmsAdapterCache() {
        String rawUrl = "https://example.com/活动?tag=春招";
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

        Campaign campaign = new Campaign();
        campaign.setId(10L);
        campaign.setStatus("ACTIVE");
        campaign.setStartAt(now.minusDays(1));
        campaign.setEndAt(now.plusDays(1));
        campaign.setSyncVersion(2L);
        when(campaignMapper.selectById(10L)).thenReturn(campaign);

        ShortLink createdCore = new ShortLink();
        createdCore.setId(100L);
        createdCore.setShortCode("CnUrl001");
        createdCore.setTargetUrl(expectedAsciiUrl);
        createdCore.setStatus(ShortLinkStatus.ACTIVE);
        when(shortLinkCoreService.createShortLink(any(CreateShortLinkCommand.class))).thenReturn(createdCore);

        doAnswer(invocation -> {
            TrackingLink link = invocation.getArgument(0);
            link.setId(30L);
            return 1;
        }).when(trackingLinkMapper).insert(any(TrackingLink.class));

        TrackingLink saved = new TrackingLink();
        saved.setId(30L);
        saved.setCampaignId(10L);
        saved.setChannel("wechat");
        saved.setShortCode("CnUrl001");
        saved.setTargetUrl(expectedAsciiUrl);
        saved.setStatus("ACTIVE");
        saved.setCreatedAt(now);
        saved.setUpdatedAt(now);
        when(trackingLinkMapper.selectById(30L)).thenReturn(saved);

        TrackingLinkResponse response = trackingLinkService.create(
                10L,
                new TrackingLinkCreateRequest("wechat", rawUrl, "ACTIVE")
        );

        assertThat(response.targetUrl()).isEqualTo(expectedAsciiUrl);
        assertThat(response.shortCode()).isEqualTo("CnUrl001");

        ArgumentCaptor<CreateShortLinkCommand> cmdCaptor = ArgumentCaptor.forClass(CreateShortLinkCommand.class);
        verify(shortLinkCoreService).createShortLink(cmdCaptor.capture());
        CreateShortLinkCommand cmd = cmdCaptor.getValue();
        assertThat(cmd.targetUrl()).isEqualTo(expectedAsciiUrl);
        assertThat(cmd.status()).isEqualTo(ShortLinkStatus.ACTIVE);
        assertThat(cmd.statusReason()).isNull();
        assertThat(cmd.validFrom()).isEqualTo(campaign.getStartAt());
        assertThat(cmd.validUntil()).isEqualTo(campaign.getEndAt());
        assertThat(cmd.bizType()).isEqualTo("MARKETING");
        assertThat(cmd.bizId()).isEqualTo("10");
        assertThat(cmd.syncVersion()).isEqualTo(2L);

        ArgumentCaptor<TrackingLink> linkCaptor = ArgumentCaptor.forClass(TrackingLink.class);
        verify(trackingLinkMapper).insert(linkCaptor.capture());
        assertThat(linkCaptor.getValue().getShortCode()).isEqualTo("CnUrl001");
        assertThat(linkCaptor.getValue().getTargetUrl()).isEqualTo(expectedAsciiUrl);
        verify(clickEventAdapter).cacheBinding("CnUrl001", 10L, 30L, "wechat");
    }

    @Test
    void doesNotCreateCoreShortLinkWhenCampaignDoesNotExist() {
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> trackingLinkService.create(
                404L,
                new TrackingLinkCreateRequest("wechat", "https://example.com/missing-campaign", "ACTIVE")
        )).isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(shortLinkCoreService, trackingLinkMapper, clickEventAdapter);
    }

    @Test
    void propagatesShortCodeGenerationExceptionWithoutPersistingBindingOrWarmingCache() {
        Campaign campaign = new Campaign();
        campaign.setId(10L);
        campaign.setStatus("ACTIVE");
        when(campaignMapper.selectById(10L)).thenReturn(campaign);
        when(shortLinkCoreService.createShortLink(any(CreateShortLinkCommand.class)))
                .thenThrow(new ShortCodeGenerationException(5, null));

        assertThatThrownBy(() -> trackingLinkService.create(
                10L,
                new TrackingLinkCreateRequest("douyin", "https://example.com/collide", "ACTIVE")
        )).isInstanceOf(ShortCodeGenerationException.class);

        verifyNoInteractions(trackingLinkMapper, clickEventAdapter);
    }

    @Test
    void rejectsTargetUrlWhoseEncodedLengthExceedsLimitBeforeDatabaseAccess() {
        String overEncodedLimit = "https://example.com/" + "活".repeat(250);
        assertThat(overEncodedLimit.length()).isLessThan(2048);

        assertThatThrownBy(() -> trackingLinkService.create(
                10L,
                new TrackingLinkCreateRequest("wechat", overEncodedLimit, "ACTIVE")
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2048");

        verifyNoInteractions(campaignMapper, shortLinkCoreService, trackingLinkMapper, clickEventAdapter);
    }

    @Test
    void returnsTrackingLinkWhenShortCodeMatchesExactly() {
        TrackingLink persisted = createTrackingLink("DyCode01");
        when(trackingLinkMapper.selectByShortCode("DyCode01")).thenReturn(persisted);

        TrackingLinkResponse response = trackingLinkService.getByShortCode("DyCode01");

        assertThat(response.id()).isEqualTo(20L);
        assertThat(response.shortCode()).isEqualTo("DyCode01");
    }

    @Test
    void throwsNotFoundWhenMapperReturnsNullForShortCode() {
        when(trackingLinkMapper.selectByShortCode("NoSuch01")).thenReturn(null);

        assertThatThrownBy(() -> trackingLinkService.getByShortCode("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("NoSuch01");
    }

    @Test
    void throwsNotFoundWhenShortCodeHasTrailingSpaceDespiteMapperReturningPaddedMatch() {
        TrackingLink persisted = createTrackingLink("DyCode01");
        when(trackingLinkMapper.selectByShortCode("DyCode01 ")).thenReturn(persisted);

        assertThatThrownBy(() -> trackingLinkService.getByShortCode("DyCode01 "))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("DyCode01 ");
    }

    @Test
    void throwsNotFoundWhenShortCodeCaseMismatchesMapperResult() {
        TrackingLink persisted = createTrackingLink("DyCode01");
        when(trackingLinkMapper.selectByShortCode("dycode01")).thenReturn(persisted);

        assertThatThrownBy(() -> trackingLinkService.getByShortCode("dycode01"))
                .isInstanceOf(TrackingLinkNotFoundException.class)
                .hasMessageContaining("dycode01");
    }

    private TrackingLink createTrackingLink(String shortCode) {
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
        TrackingLink link = new TrackingLink();
        link.setId(20L);
        link.setCampaignId(10L);
        link.setChannel("douyin");
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/landing");
        link.setStatus("ACTIVE");
        link.setCreatedAt(now);
        link.setUpdatedAt(now);
        return link;
    }
}
