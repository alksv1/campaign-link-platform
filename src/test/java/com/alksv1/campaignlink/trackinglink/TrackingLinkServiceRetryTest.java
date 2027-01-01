package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortCodeGenerator;
import com.alksv1.campaignlink.shortlink.service.impl.ShortLinkCoreServiceImpl;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tracking_link_retry;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false"
})
@AutoConfigureMockMvc
class TrackingLinkServiceRetryTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private TrackingLinkService trackingLinkService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ShortCodeGenerator shortCodeGenerator;

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM tracking_link");
        jdbc.update("DELETE FROM short_link");
        jdbc.update("DELETE FROM campaign");
    }

    @Test
    void retriesAfterDuplicateKeyExceptionAndPersistsInCleanTransaction() {
        long campaignId = createCampaign("冲突重试活动");
        insertExistingLink(campaignId, "Collid01");
        insertExistingLink(campaignId, "Collid02");

        String bizKey = "MARKETING:" + campaignId;
        String targetUrl = "https://example.com/retry-success";
        when(shortCodeGenerator.generate(bizKey, targetUrl))
                .thenReturn("Collid01", "Collid02", "Fresh003");

        TrackingLinkResponse created = trackingLinkService.create(
                campaignId,
                new TrackingLinkCreateRequest("wechat", targetUrl, null)
        );

        assertThat(created.id()).isPositive();
        assertThat(created.shortCode()).isEqualTo("Fresh003");
        assertThat(created.status()).isEqualTo("DRAFT");
        verify(shortCodeGenerator, times(3)).generate(bizKey, targetUrl);

        TrackingLinkResponse persisted = trackingLinkService.getByShortCode("Fresh003");
        assertThat(persisted.id()).isEqualTo(created.id());
        assertThat(trackingLinkMapper.countByCampaignId(campaignId)).isEqualTo(3L);
        assertThat(shortLinkMapper.selectByShortCode("Fresh003")).isNotNull();
    }

    @Test
    void throwsShortCodeGenerationExceptionAndReturns503WhenRetriesExhausted() throws Exception {
        long campaignId = createCampaign("冲突耗尽活动");
        insertExistingLink(campaignId, "Always01");

        String bizKey = "MARKETING:" + campaignId;
        String targetUrl = "https://example.com/retry-exhausted";
        when(shortCodeGenerator.generate(bizKey, targetUrl)).thenReturn("Always01");

        assertThatThrownBy(() -> trackingLinkService.create(
                campaignId,
                new TrackingLinkCreateRequest("douyin", targetUrl, "ACTIVE")
        ))
                .isInstanceOf(ShortCodeGenerationException.class)
                .hasMessageContaining(String.valueOf(ShortLinkCoreServiceImpl.MAX_SHORT_CODE_ATTEMPTS))
                .hasCauseInstanceOf(DuplicateKeyException.class);

        verify(shortCodeGenerator, times(ShortLinkCoreServiceImpl.MAX_SHORT_CODE_ATTEMPTS))
                .generate(bizKey, targetUrl);
        assertThat(trackingLinkMapper.countByCampaignId(campaignId)).isEqualTo(1L);

        mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"douyin","targetUrl":"https://example.com/retry-exhausted"}
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SHORT_CODE_GENERATION_FAILED"))
                .andExpect(jsonPath("$.detail").value(containsString("5")));
    }

    private long createCampaign(String name) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private void insertExistingLink(long campaignId, String shortCode) {
        ShortLink core = new ShortLink();
        core.setShortCode(shortCode);
        core.setTargetUrl("https://example.com/seed/" + shortCode);
        core.setStatus(ShortLinkStatus.DISABLED);
        core.setStatusReason("TRACKING_LINK_NOT_ACTIVE");
        core.setAppId("campaign-link");
        core.setBizType("MARKETING");
        core.setBizId(String.valueOf(campaignId));
        core.setSyncVersion(0L);
        shortLinkMapper.insert(core);

        TrackingLink existing = new TrackingLink();
        existing.setCampaignId(campaignId);
        existing.setChannel("seed");
        existing.setShortCode(shortCode);
        existing.setTargetUrl("https://example.com/seed/" + shortCode);
        trackingLinkMapper.insert(existing);
    }
}
