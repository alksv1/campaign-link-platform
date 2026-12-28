package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkCreatedEvent;
import com.alksv1.campaignlink.trackinglink.event.TrackingLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.trackinglink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.trackinglink.service.impl.TrackingLinkServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;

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
    private CampaignService campaignService;

    @Mock
    private ShortCodeGenerator shortCodeGenerator;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private TrackingLinkServiceImpl trackingLinkService;

    @BeforeEach
    void setUp() {
        trackingLinkService = new TrackingLinkServiceImpl(
                trackingLinkMapper,
                campaignService,
                shortCodeGenerator,
                transactionManager,
                eventPublisher
        );
    }

    @Test
    void publishesTrackingLinkStatusUpdatedEventWhenUpdateStatusSucceeds() {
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

        when(trackingLinkMapper.updateStatusById(20L, "DISABLED")).thenReturn(1);
        when(trackingLinkMapper.selectById(20L)).thenReturn(persisted);

        TrackingLinkResponse response = trackingLinkService.updateStatus(
                20L,
                new TrackingLinkStatusUpdateRequest("DISABLED")
        );

        assertThat(response.id()).isEqualTo(20L);
        assertThat(response.status()).isEqualTo("DISABLED");
        verify(eventPublisher).publishEvent(new TrackingLinkStatusUpdatedEvent(20L, "DyCode01"));
    }

    @Test
    void doesNotPublishEventWhenUpdatedTrackingLinkDoesNotExist() {
        when(trackingLinkMapper.updateStatusById(404L, "DISABLED")).thenReturn(0);
        when(trackingLinkMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> trackingLinkService.updateStatus(
                404L,
                new TrackingLinkStatusUpdateRequest("DISABLED")
        )).isInstanceOf(TrackingLinkNotFoundException.class);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void listsShortCodesByCampaignIdDirectlyWithoutCallingCampaignService() {
        when(trackingLinkMapper.selectShortCodesByCampaignId(10L))
                .thenReturn(List.of("Code0001", "Code0002"));

        List<String> shortCodes = trackingLinkService.listShortCodesByCampaignId(10L);

        assertThat(shortCodes).containsExactly("Code0001", "Code0002");
        verify(trackingLinkMapper).selectShortCodesByCampaignId(10L);
        verifyNoInteractions(campaignService);
    }

    @Test
    void normalizesNonAsciiTargetUrlToAsciiBeforeGeneratingShortCodeAndPersisting() {
        String rawUrl = "https://example.com/活动?tag=春招";
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

        when(shortCodeGenerator.generate(10L, expectedAsciiUrl)).thenReturn("CnUrl001");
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
        verify(shortCodeGenerator).generate(10L, expectedAsciiUrl);
        ArgumentCaptor<TrackingLink> captor = ArgumentCaptor.forClass(TrackingLink.class);
        verify(trackingLinkMapper).insert(captor.capture());
        assertThat(captor.getValue().getTargetUrl()).isEqualTo(expectedAsciiUrl);
        verify(eventPublisher).publishEvent(new TrackingLinkCreatedEvent(30L, "CnUrl001"));
    }

    @Test
    void doesNotPublishCreatedEventWhenCampaignDoesNotExist() {
        when(campaignService.getById(404L)).thenThrow(new CampaignNotFoundException(404L));

        assertThatThrownBy(() -> trackingLinkService.create(
                404L,
                new TrackingLinkCreateRequest("wechat", "https://example.com/missing-campaign", "ACTIVE")
        )).isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(shortCodeGenerator, trackingLinkMapper, eventPublisher);
    }

    @Test
    void doesNotPublishCreatedEventWhenShortCodeCollisionsExhaustRetries() {
        when(shortCodeGenerator.generate(10L, "https://example.com/collide")).thenReturn("DupCode1");
        when(trackingLinkMapper.insert(any(TrackingLink.class)))
                .thenThrow(new DuplicateKeyException("duplicate short_code"));

        assertThatThrownBy(() -> trackingLinkService.create(
                10L,
                new TrackingLinkCreateRequest("douyin", "https://example.com/collide", "ACTIVE")
        )).isInstanceOf(ShortCodeGenerationException.class);

        verifyNoInteractions(eventPublisher);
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

        verifyNoInteractions(campaignService, shortCodeGenerator, trackingLinkMapper);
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
        // Simulate MySQL utf8mb4_bin PAD SPACE semantics where 'DyCode01 ' matches 'DyCode01'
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
