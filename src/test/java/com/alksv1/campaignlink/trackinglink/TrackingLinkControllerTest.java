package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tracking_link_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@Transactional
class TrackingLinkControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Test
    void createsAndQueriesTrackingLinksByIdShortCodeAndCampaignId() throws Exception {
        long campaignId = createCampaign("春季投放活动");

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());

        MvcResult createdResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/landing?utm_source=wx"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", matchesPattern("/api/tracking-links/[1-9][0-9]*")))
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.channel").value("wechat"))
                .andExpect(jsonPath("$.shortCode", matchesPattern("^[0-9A-Za-z]{8}$")))
                .andExpect(jsonPath("$.targetUrl").value("https://example.com/landing?utm_source=wx"))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.createdAt").exists())
                .andExpect(jsonPath("$.updatedAt").exists())
                .andReturn();

        String location = createdResult.getResponse().getHeader("Location");
        String body = createdResult.getResponse().getContentAsString();
        String shortCode = extractShortCode(body);

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.shortCode").value(shortCode))
                .andExpect(jsonPath("$.status").value("DRAFT"));

        mvc.perform(get("/api/tracking-links/code/{shortCode}", shortCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.channel").value("wechat"))
                .andExpect(jsonPath("$.shortCode").value(shortCode));

        mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"http://example.com:8080/promo","status":"ACTIVE"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$[0].targetUrl").value("http://example.com:8080/promo"))
                .andExpect(jsonPath("$[1].shortCode").value(shortCode));
    }

    @Test
    void returnsNotFoundProblemDetailForMissingCampaignAndTrackingLink() throws Exception {
        mvc.perform(post("/api/campaigns/999/tracking-links")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/landing"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));

        mvc.perform(get("/api/campaigns/999/tracking-links"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));

        mvc.perform(get("/api/tracking-links/999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));

        mvc.perform(get("/api/tracking-links/code/NoSuch01"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("NoSuch01")));

        mvc.perform(patch("/api/tracking-links/999/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"ACTIVE"}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));
    }

    @Test
    void updatesTrackingLinkStatus() throws Exception {
        long campaignId = createCampaign("状态切换活动");

        MvcResult createdResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/status-flow"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andReturn();

        String location = createdResult.getResponse().getHeader("Location");

        for (String targetStatus : new String[]{"ACTIVE", "ACTIVE", "PAUSED", "DISABLED", "DRAFT"}) {
            mvc.perform(patch(location + "/status")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"" + targetStatus + "\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.campaignId").value(campaignId))
                    .andExpect(jsonPath("$.status").value(targetStatus))
                    .andExpect(jsonPath("$.updatedAt").exists());
        }

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"status\":null}",
            "{\"status\":\"\"}",
            "{\"status\":\"  \"}",
            "{\"status\":\"INVALID\"}",
            "{\"status\":\"ENDED\"}",
            "{\"status\":\"active\"}"
    })
    void rejectsInvalidStatusUpdateRequest(String body) throws Exception {
        long campaignId = createCampaign("状态参数校验活动");

        MvcResult createdResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/status-invalid"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();

        String location = createdResult.getResponse().getHeader("Location");

        mvc.perform(patch(location + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"channel\":\"  \",\"targetUrl\":\"https://example.com\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"  \"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"ftp://example.com/file\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"javascript:alert(1)\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"example.com/path\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"https:///path\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"https://example.com:99999/path\"}",
            "{\"channel\":\"wechat\",\"targetUrl\":\"https://example.com\",\"status\":\"INVALID\"}"
    })
    void rejectsInvalidCreateRequest(String body) throws Exception {
        long campaignId = createCampaign("参数校验活动");

        mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void rejectsInvalidPathVariables() throws Exception {
        mvc.perform(post("/api/campaigns/0/tracking-links")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/campaigns/0/tracking-links"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/tracking-links/0"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/tracking-links/code/   "))
                .andExpect(status().isBadRequest());
        mvc.perform(patch("/api/tracking-links/0/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"ACTIVE"}
                                """))
                .andExpect(status().isBadRequest());
    }

    private long createCampaign(String name) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private static String extractShortCode(String json) {
        int keyIndex = json.indexOf("\"shortCode\":\"");
        int start = keyIndex + "\"shortCode\":\"".length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
