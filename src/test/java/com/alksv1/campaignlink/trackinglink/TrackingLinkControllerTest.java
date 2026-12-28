package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tracking_link_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class TrackingLinkControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Test
    void createsAndQueriesTrackingLinksByIdShortCodeAndCampaignId() throws Exception {
        long campaignId = createCampaign("春季投放活动");

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));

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
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.items[0].targetUrl").value("http://example.com:8080/promo"))
                .andExpect(jsonPath("$.items[1].shortCode").value(shortCode));
    }

    @Test
    void paginatesTrackingLinksByCampaignIdOrderedByIdDesc() throws Exception {
        long campaignA = createCampaign("分页测试活动A");
        long campaignB = createCampaign("分页测试活动B");

        List<Long> idsA = new ArrayList<>();
        for (int i = 1; i <= 21; i++) {
            idsA.add(insertLink(campaignA, "wechat", String.format("CodeA%03d", i)));
        }
        insertLink(campaignB, "douyin", "CodeB001");
        insertLink(campaignB, "douyin", "CodeB002");

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(20))
                .andExpect(jsonPath("$.items[0].id").value(idsA.get(20)))
                .andExpect(jsonPath("$.items[19].id").value(idsA.get(1)));

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignA).param("page", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(idsA.get(0)));

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignA)
                        .param("page", "2")
                        .param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(5))
                .andExpect(jsonPath("$.items.length()").value(5))
                .andExpect(jsonPath("$.items[0].id").value(idsA.get(15)))
                .andExpect(jsonPath("$.items[4].id").value(idsA.get(11)));

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignA)
                        .param("page", "6")
                        .param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(6))
                .andExpect(jsonPath("$.size").value(5))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(5))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "page, 0",
            "page, -1",
            "size, 0",
            "size, 101"
    })
    void rejectsInvalidPaginationQueryParameters(String paramName, String paramValue) throws Exception {
        long campaignId = createCampaign("分页参数校验活动");

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .param(paramName, paramValue))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors." + paramName).isNotEmpty());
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
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void normalizesChineseTargetUrlToAsciiOnCreateAndPersistsEncodedUrl() throws Exception {
        long campaignId = createCampaign("中文路径活动");
        String expectedAsciiUrl = "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B";

        MvcResult createdResult = mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"channel":"wechat","targetUrl":"https://example.com/活动?tag=春招","status":"ACTIVE"}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.targetUrl").value(expectedAsciiUrl))
                .andReturn();

        String location = createdResult.getResponse().getHeader("Location");
        String shortCode = extractShortCode(createdResult.getResponse().getContentAsString());

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.targetUrl").value(expectedAsciiUrl));

        mvc.perform(get("/api/tracking-links/code/{shortCode}", shortCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.targetUrl").value(expectedAsciiUrl));
    }

    @Test
    void rejectsTargetUrlWhenRawLengthIsWithinLimitButPercentEncodedLengthExceeds2048() throws Exception {
        long campaignId = createCampaign("编码超长校验活动");
        // Raw length = 20 + 250 = 270 (<= 2048), UTF-8 percent-encoded length = 20 + 250 * 9 = 2270 (> 2048)
        String rawUrl = "https://example.com/" + "活".repeat(250);

        mvc.perform(post("/api/campaigns/{campaignId}/tracking-links", campaignId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"channel\":\"wechat\",\"targetUrl\":\"" + rawUrl + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mvc.perform(get("/api/campaigns/{campaignId}/tracking-links", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void returnsNotFoundForShortCodeWithTrailingSpaceOrCaseMismatch() throws Exception {
        long campaignId = createCampaign("短码精确匹配活动");
        insertLink(campaignId, "wechat", "AbCd1234");

        mvc.perform(get("/api/tracking-links/code/{shortCode}", "AbCd1234"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shortCode").value("AbCd1234"));

        mvc.perform(get("/api/tracking-links/code/{shortCode}", "AbCd1234 "))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("AbCd1234 ")));

        mvc.perform(get("/api/tracking-links/code/{shortCode}", "abcd1234"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("abcd1234")));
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

    private long insertLink(long campaignId, String channel, String shortCode) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/" + shortCode);
        trackingLinkMapper.insert(link);
        return link.getId();
    }

    private static String extractShortCode(String json) {
        int keyIndex = json.indexOf("\"shortCode\":\"");
        int start = keyIndex + "\"shortCode\":\"".length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
