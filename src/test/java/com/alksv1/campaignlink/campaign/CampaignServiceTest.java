package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.event.CampaignUpdatedEvent;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.impl.CampaignServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CampaignServiceTest {

    @Mock
    private CampaignMapper campaignMapper;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private CampaignServiceImpl campaignService;

    @BeforeEach
    void setUp() {
        campaignService = new CampaignServiceImpl(campaignMapper, eventPublisher);
    }

    @Test
    void publishesCampaignUpdatedEventWhenUpdateSucceeds() {
        LocalDateTime now = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
        Campaign persisted = new Campaign();
        persisted.setId(10L);
        persisted.setName("618 大促");
        persisted.setStatus("PAUSED");
        persisted.setCreatedAt(now);
        persisted.setUpdatedAt(now);

        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(1);
        when(campaignMapper.selectById(10L)).thenReturn(persisted);

        CampaignResponse response = campaignService.update(
                10L,
                new CampaignUpdateRequest("618 大促", "PAUSED", null, null)
        );

        assertThat(response.id()).isEqualTo(10L);
        assertThat(response.status()).isEqualTo("PAUSED");
        verify(eventPublisher).publishEvent(new CampaignUpdatedEvent(10L));
    }

    @Test
    void doesNotPublishEventWhenUpdatedCampaignDoesNotExist() {
        when(campaignMapper.updateById(any(Campaign.class))).thenReturn(0);
        when(campaignMapper.selectById(404L)).thenReturn(null);

        assertThatThrownBy(() -> campaignService.update(
                404L,
                new CampaignUpdateRequest("不存在活动", "PAUSED", null, null)
        )).isInstanceOf(CampaignNotFoundException.class);

        verifyNoInteractions(eventPublisher);
    }
}
