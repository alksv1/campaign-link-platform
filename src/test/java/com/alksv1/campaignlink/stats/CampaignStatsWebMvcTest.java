package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.config.TimeConfig;
import com.alksv1.campaignlink.stats.controller.CampaignStatsController;
import com.alksv1.campaignlink.stats.mapper.CampaignStatsReadMapper;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.service.impl.CampaignStatsServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(CampaignStatsController.class)
@Import({CampaignStatsServiceImpl.class, TimeConfig.class})
class CampaignStatsWebMvcTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private CampaignMapper campaignMapper;

    @MockitoBean
    private ClickEventMapper clickEventMapper;

    @MockitoBean
    private ClickStatsMinuteMapper clickStatsMinuteMapper;

    @MockitoBean
    private CampaignStatsReadMapper readMapper;

    @ParameterizedTest
    @ValueSource(strings = {"trend", "links", "breakdown"})
    void usesStandardProblemDetailsForMissingCampaignsAndInvalidIds(String dimension) throws Exception {
        mvc.perform(get("/api/campaigns/999/stats/" + dimension))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));
        mvc.perform(get("/api/campaigns/0/stats/" + dimension))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        verifyNoInteractions(readMapper);
    }

    @ParameterizedTest
    @ValueSource(strings = {"trend", "breakdown"})
    void rejectsInvalidBoundsAndTrackingLinkIds(String dimension) throws Exception {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        String path = "/api/campaigns/1/stats/" + dimension;
        mvc.perform(get(path).param("from", "2026-06-02T01:00:00").param("to", "2026-06-01T01:00:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(get(path).param("from", "2026-01-01T00:00:00").param("to", "2026-04-01T00:00:01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
        mvc.perform(get(path).param("from", "yesterday"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
        mvc.perform(get(path).param("trackingLinkId", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        verifyNoInteractions(readMapper);
    }

    @Test
    void defaultsToMinuteAndRejectsUnsupportedGranularity() throws Exception {
        when(campaignMapper.selectById(1L)).thenReturn(new Campaign());
        mvc.perform(get("/api/campaigns/1/stats/trend"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.granularity").value("MINUTE"))
                .andExpect(jsonPath("$.points").isEmpty());
        mvc.perform(get("/api/campaigns/1/stats/trend").param("granularity", "DAY"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PARAMETER"));
    }
}
