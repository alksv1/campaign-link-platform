package com.alksv1.campaignlink.shortlink;

import com.alksv1.campaignlink.shortlink.dto.BatchSyncShortLinkCommand;
import com.alksv1.campaignlink.shortlink.dto.CreateShortLinkCommand;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.event.ShortLinkBatchSyncedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkCreatedEvent;
import com.alksv1.campaignlink.shortlink.event.ShortLinkStatusUpdatedEvent;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.shortlink.service.impl.ShortLinkCoreServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ShortLinkCoreServiceTest {

    @Mock
    private ShortLinkMapper shortLinkMapper;

    @Mock
    private ShortCodeGenerator shortCodeGenerator;

    @Mock
    private PlatformTransactionManager transactionManager;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private ShortLinkCoreServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ShortLinkCoreServiceImpl(
                shortLinkMapper,
                shortCodeGenerator,
                transactionManager,
                eventPublisher
        );
    }

    @Test
    void createsShortLinkNormalizingUrlRetryingOnCollisionAndPublishingCreatedEvent() {
        String rawUrl = "https://example.com/活动?tag=春招";
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";
        when(shortCodeGenerator.generate("MARKETING:10", expectedAsciiUrl))
                .thenReturn("Collid01", "Fresh002");

        ShortLink persisted = sampleShortLink(42L, "Fresh002", ShortLinkStatus.ACTIVE, null);
        persisted.setTargetUrl(expectedAsciiUrl);
        doAnswer(invocation -> {
            ShortLink arg = invocation.getArgument(0);
            if ("Collid01".equals(arg.getShortCode())) {
                throw new DuplicateKeyException("duplicate");
            }
            arg.setId(42L);
            return 1;
        }).when(shortLinkMapper).insert(any(ShortLink.class));
        when(shortLinkMapper.selectById(42L)).thenReturn(persisted);

        ShortLink result = service.createShortLink(new CreateShortLinkCommand(
                rawUrl, ShortLinkStatus.ACTIVE, null, null, null, null, "MARKETING", "10", 0L
        ));

        assertThat(result.getShortCode()).isEqualTo("Fresh002");
        assertThat(result.getTargetUrl()).isEqualTo(expectedAsciiUrl);
        verify(shortCodeGenerator, times(2)).generate("MARKETING:10", expectedAsciiUrl);
        verify(eventPublisher).publishEvent(new ShortLinkCreatedEvent(42L, "Fresh002"));
    }

    @Test
    void throwsShortCodeGenerationExceptionWhenRetriesExhausted() {
        when(shortCodeGenerator.generate("MARKETING:10", "https://example.com/collide")).thenReturn("DupCode1");
        when(shortLinkMapper.insert(any(ShortLink.class))).thenThrow(new DuplicateKeyException("duplicate"));

        assertThatThrownBy(() -> service.createShortLink(new CreateShortLinkCommand(
                "https://example.com/collide", ShortLinkStatus.ACTIVE, null, null, null, null, "MARKETING", "10", 0L
        ))).isInstanceOf(ShortCodeGenerationException.class);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void updatesSingleShortLinkStatusAndPublishesEventWhileRejectingMissingOrTrailingSpaceCodes() {
        ShortLink existing = sampleShortLink(1L, "Stat0001", ShortLinkStatus.ACTIVE, null);
        ShortLink updated = sampleShortLink(1L, "Stat0001", ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED");
        when(shortLinkMapper.selectByShortCode("Stat0001")).thenReturn(existing, updated);

        ShortLink result = service.updateStatus("Stat0001", ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED");

        assertThat(result.getStatus()).isEqualTo(ShortLinkStatus.DISABLED);
        verify(shortLinkMapper).updateStatusByShortCode("Stat0001", ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED");
        verify(eventPublisher).publishEvent(new ShortLinkStatusUpdatedEvent("Stat0001"));

        assertThatThrownBy(() -> service.updateStatus("Stat0001 ", ShortLinkStatus.ACTIVE))
                .isInstanceOf(ShortLinkNotFoundException.class);
        when(shortLinkMapper.selectByShortCode("Missing1")).thenReturn(null);
        assertThatThrownBy(() -> service.updateStatus("Missing1", ShortLinkStatus.ACTIVE))
                .isInstanceOf(ShortLinkNotFoundException.class);
    }

    @Test
    void batchSyncsEligibleLinksAppliesOverridesAndPublishesBatchEvent() {
        LocalDateTime validFrom = LocalDateTime.of(2026, 6, 1, 0, 0, 0);
        LocalDateTime validUntil = LocalDateTime.of(2026, 6, 30, 23, 59, 59);
        BatchSyncShortLinkCommand command = new BatchSyncShortLinkCommand(
                ShortLinkStatus.ACTIVE,
                null,
                List.of(new BatchSyncShortLinkCommand.StatusGroupOverride(
                        ShortLinkStatus.DISABLED,
                        "TRACKING_LINK_DISABLED",
                        List.of("Code0002")
                )),
                true,
                validFrom,
                validUntil,
                5L,
                "campaign_unblocked"
        );
        when(shortLinkMapper.selectShortCodesByBizAndMaxSyncVersion("MARKETING", "77", 5L))
                .thenReturn(List.of("Code0001", "Code0002"));

        List<String> affected = service.batchSyncByBiz("MARKETING", "77", command);

        assertThat(affected).containsExactly("Code0001", "Code0002");
        verify(shortLinkMapper).batchSyncByBiz(
                "MARKETING", "77", ShortLinkStatus.ACTIVE, null, true, validFrom, validUntil, 5L
        );
        verify(shortLinkMapper).batchUpdateStatusByBizAndShortCodes(
                "MARKETING", "77", 5L, ShortLinkStatus.DISABLED, "TRACKING_LINK_DISABLED", List.of("Code0002")
        );
        verify(eventPublisher).publishEvent(new ShortLinkBatchSyncedEvent(
                "MARKETING", "77", List.of("Code0001", "Code0002"), "campaign_unblocked"
        ));
    }

    @Test
    void skipsBatchSyncWritesAndEventsWhenNoEligibleLinksExistForSyncVersion() {
        BatchSyncShortLinkCommand staleCommand = BatchSyncShortLinkCommand.uniform(
                ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED", false, null, null, 1L, "stale_block"
        );
        when(shortLinkMapper.selectShortCodesByBizAndMaxSyncVersion("MARKETING", "77", 1L))
                .thenReturn(List.of());

        List<String> affected = service.batchSyncByBiz("MARKETING", "77", staleCommand);

        assertThat(affected).isEmpty();
        verify(shortLinkMapper).selectShortCodesByBizAndMaxSyncVersion("MARKETING", "77", 1L);
        verifyNoMoreInteractions(shortLinkMapper);
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void findsByShortCodeStrictlyRejectingCaseMismatchAndTrailingSpace() {
        ShortLink stored = sampleShortLink(1L, "AbCd1234", ShortLinkStatus.ACTIVE, null);
        when(shortLinkMapper.selectByShortCode("AbCd1234")).thenReturn(stored);
        when(shortLinkMapper.selectByShortCode("AbCd1234 ")).thenReturn(stored);
        when(shortLinkMapper.selectByShortCode("abcd1234")).thenReturn(stored);

        assertThat(service.findByShortCode("AbCd1234")).contains(stored);
        assertThat(service.findByShortCode("AbCd1234 ")).isEmpty();
        assertThat(service.findByShortCode("abcd1234")).isEmpty();
        assertThat(service.findByShortCode("   ")).isEmpty();
        assertThat(service.findByShortCode(null)).isEmpty();
    }

    private static ShortLink sampleShortLink(long id, String shortCode, ShortLinkStatus status, String statusReason) {
        ShortLink link = new ShortLink();
        link.setId(id);
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/" + shortCode);
        link.setStatus(status);
        link.setStatusReason(statusReason);
        link.setAppId("campaign-link");
        link.setBizType("MARKETING");
        link.setBizId("10");
        return link;
    }
}
