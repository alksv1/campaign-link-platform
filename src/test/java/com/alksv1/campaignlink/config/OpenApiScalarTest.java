package com.alksv1.campaignlink.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:openapi_scalar_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
class OpenApiScalarTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void exposesOpenApiSpecWithAllCoreEndpoints() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.openapi").value(startsWith("3.")))
                .andExpect(jsonPath("$.info.title").value("CampaignLink Platform API"))
                .andExpect(jsonPath("$.info.version").value("v0.4.0"))
                .andExpect(jsonPath("$.paths['/api/campaigns'].post").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns'].get").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}'].put").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}/block'].post").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}/unblock'].post").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{campaignId}/tracking-links'].post").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{campaignId}/tracking-links'].get").exists())
                .andExpect(jsonPath("$.paths['/api/tracking-links/{id}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/tracking-links/code/{shortCode}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/tracking-links/{id}/status'].patch").exists())
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get").exists())
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get.description").value(containsString("curl -i http://localhost:8080/r/{shortCode}")))
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get.responses['302']").exists())
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get.responses['404']").exists())
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get.responses['410']").exists())
                .andExpect(jsonPath("$.paths['/r/{shortCode}'].get.responses['503']").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{campaignId}/stats'].get").exists())
                .andExpect(jsonPath("$.paths['/api/hotkeys'].get").exists());
    }

    @Test
    void exposesDocumentedPublicDtoSchemasAndExcludesInternalDtos() throws Exception {
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.description").value("创建营销活动请求"))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.name.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.status.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.status.default").value("DRAFT"))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "ENDED")))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.startAt.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.CampaignCreateRequest.properties.endAt.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.description").value("更新营销活动请求"))
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.properties.name.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.properties.status.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "ENDED")))
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.properties.startAt.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.CampaignUpdateRequest.properties.endAt.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.description").value("营销活动响应"))
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.id.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.name.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.status.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "ENDED", "BLOCKED", "BANNED")))
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.banVersion.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignBlockRequest.description").value("风控紧急封禁活动请求"))
                .andExpect(jsonPath("$.components.schemas.CampaignBlockRequest.properties.reason.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignUnblockRequest.description").value("解除活动风控封禁请求"))
                .andExpect(jsonPath("$.components.schemas.CampaignUnblockRequest.properties.targetStatus.enum", contains("PAUSED", "ACTIVE")))
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.startAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.endAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.createdAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignResponse.properties.updatedAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.description").value("创建渠道短链请求"))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.properties.channel.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.properties.targetUrl.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.properties.status.description").value(containsString("可选")))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.properties.status.default").value("DRAFT"))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkCreateRequest.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "DISABLED")))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkStatusUpdateRequest.description").value("更新渠道短链状态请求"))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkStatusUpdateRequest.properties.status.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkStatusUpdateRequest.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "DISABLED")))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.description").value("渠道短链响应"))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.id.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.campaignId.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.channel.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.shortCode.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.targetUrl.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.status.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.status.enum", contains("DRAFT", "ACTIVE", "PAUSED", "DISABLED")))
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.createdAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.TrackingLinkResponse.properties.updatedAt.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignStatsResponse.description").value("活动点击统计响应"))
                .andExpect(jsonPath("$.components.schemas.CampaignStatsResponse.properties.campaignId.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignStatsResponse.properties.totalClicks.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.CampaignStatsResponse.properties.channelStats.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.ChannelClickStats.description").value("渠道点击统计项"))
                .andExpect(jsonPath("$.components.schemas.ChannelClickStats.properties.channel.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.ChannelClickStats.properties.clicks.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.HotkeysResponse.description").value("实时热点探测与 L1 自动晋升观测响应"))
                .andExpect(jsonPath("$.components.schemas.HotkeysResponse.properties.hotkeys.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.HotkeyItemResponse.description").value("单条实时热点短码观测项"))
                .andExpect(jsonPath("$.components.schemas.HotkeyItemResponse.properties.state.description").isNotEmpty())
                .andExpect(jsonPath("$.components.schemas.RedirectTarget").doesNotExist())
                .andExpect(jsonPath("$.components.schemas.ClickEventRecordCommand").doesNotExist());
    }

    @Test
    void servesScalarUiHtmlPage() throws Exception {
        MvcResult result = mvc.perform(get("/scalar")).andReturn();
        int statusCode = result.getResponse().getStatus();

        if (statusCode >= 300 && statusCode < 400) {
            String location = result.getResponse().getHeader(HttpHeaders.LOCATION);
            assertThat(location).isNotBlank();
            result = mvc.perform(get(location)).andExpect(status().isOk()).andReturn();
        } else {
            assertThat(statusCode).isEqualTo(200);
        }

        assertThat(result.getResponse().getContentType()).containsIgnoringCase(MediaType.TEXT_HTML_VALUE);
        String html = result.getResponse().getContentAsString();
        assertThat(html).containsIgnoringCase("<html");
        assertThat(html).containsIgnoringCase("scalar");
        assertThat(html).contains("/v3/api-docs");
    }
}
