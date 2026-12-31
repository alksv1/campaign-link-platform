package com.alksv1.campaignlink.risk;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:campaign_risk_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.risk.ban-sync-on-startup=false"
})
@AutoConfigureMockMvc
@Transactional
class CampaignRiskControlControllerTest {

    private static final String BASE = "/api/campaigns";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Test
    void blocksRejectsRegularPutAndUnblocksWithMonotonicBanVersion() throws Exception {
        long campaignId = insertCampaign("风控测试活动", "ACTIVE");

        // 1. Block increments banVersion 0 -> 1, trims reason, sets BLOCKED & blockedAt
        mvc.perform(post(BASE + "/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"  违规推广内容  "}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(campaignId))
                .andExpect(jsonPath("$.status").value("BLOCKED"))
                .andExpect(jsonPath("$.banVersion").value(1))
                .andExpect(jsonPath("$.blockReason").value("违规推广内容"))
                .andExpect(jsonPath("$.blockedAt").isNotEmpty());

        // 2. Repeated block is idempotent-friendly and monotonically increments banVersion 1 -> 2
        mvc.perform(post(BASE + "/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"升级封禁原因"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("BLOCKED"))
                .andExpect(jsonPath("$.banVersion").value(2))
                .andExpect(jsonPath("$.blockReason").value("升级封禁原因"));

        // 3. Listing with status=BLOCKED finds the blocked campaign
        mvc.perform(get(BASE).param("status", "BLOCKED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(campaignId))
                .andExpect(jsonPath("$.items[0].banVersion").value(2));

        // 4. Regular PUT on BLOCKED campaign is rejected with 409 Conflict (CAMPAIGN_BLOCKED)
        mvc.perform(put(BASE + "/{id}", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"尝试绕过封禁","status":"ACTIVE"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_BLOCKED"));

        // 5. Unblock without body defaults to PAUSED, increments banVersion 2 -> 3, clears block fields
        mvc.perform(post(BASE + "/{id}/unblock", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAUSED"))
                .andExpect(jsonPath("$.banVersion").value(3))
                .andExpect(jsonPath("$.blockReason").value(nullValue()))
                .andExpect(jsonPath("$.blockedAt").value(nullValue()));

        // 6. Unblocking an already non-BLOCKED campaign returns 409 CAMPAIGN_NOT_BLOCKED
        mvc.perform(post(BASE + "/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_BLOCKED"));

        // 7. Re-block (v4) and unblock directly to ACTIVE (v5)
        mvc.perform(post(BASE + "/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"再次封禁"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.banVersion").value(4));

        mvc.perform(post(BASE + "/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"ACTIVE"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.banVersion").value(5))
                .andExpect(jsonPath("$.blockReason").value(nullValue()))
                .andExpect(jsonPath("$.blockedAt").value(nullValue()));
    }

    @Test
    void validatesRequestsAndHandlesMissingCampaignsForBlockAndUnblock() throws Exception {
        long campaignId = insertCampaign("参数校验活动", "ACTIVE");

        mvc.perform(post(BASE + "/{id}/block", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"   "}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors").isNotEmpty());

        mvc.perform(post(BASE + "/999999/block")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"reason":"not-found"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));

        mvc.perform(post(BASE + "/999999/unblock")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"PAUSED"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));

        mvc.perform(post(BASE + "/{id}/unblock", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetStatus":"BLOCKED"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors").isNotEmpty());
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }
}
