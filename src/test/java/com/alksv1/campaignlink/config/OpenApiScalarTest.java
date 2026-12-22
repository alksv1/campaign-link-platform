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
                .andExpect(jsonPath("$.info.version").value("v0.1.0"))
                .andExpect(jsonPath("$.paths['/api/campaigns'].post").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns'].get").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}'].get").exists())
                .andExpect(jsonPath("$.paths['/api/campaigns/{id}'].put").exists())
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
                .andExpect(jsonPath("$.paths['/api/campaigns/{campaignId}/stats'].get").exists());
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
