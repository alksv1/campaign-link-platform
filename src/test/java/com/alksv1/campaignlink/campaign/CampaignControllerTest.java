package com.alksv1.campaignlink.campaign;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:campaign_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@AutoConfigureMockMvc
@Transactional
class CampaignControllerTest {

    private static final String BASE = "/api/campaigns";

    @Autowired
    private MockMvc mvc;

    @Test
    void createsReadsUpdatesAndListsCampaigns() throws Exception {
        mvc.perform(get(BASE)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());

        String location = mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"春季活动","startAt":"2026-03-01T09:00:00","endAt":"2026-03-08T09:00:00"}
                        """))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", matchesPattern("/api/campaigns/[1-9][0-9]*")))
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.createdAt").exists())
                .andExpect(jsonPath("$.updatedAt").exists())
                .andReturn().getResponse().getHeader("Location");

        mvc.perform(get(location))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("春季活动"))
                .andExpect(jsonPath("$.startAt").value("2026-03-01T09:00:00"));

        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"夏季活动","status":"PAUSED"}
                        """))
                .andExpect(status().isCreated());

        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(put(location).contentType(MediaType.APPLICATION_JSON).content("""
                            {"name":"春季促销","status":"ACTIVE"}
                            """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACTIVE"))
                    .andExpect(jsonPath("$.startAt").doesNotExist())
                    .andExpect(jsonPath("$.endAt").doesNotExist());
        }

        mvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("夏季活动"))
                .andExpect(jsonPath("$[0].status").value("PAUSED"))
                .andExpect(jsonPath("$[1].name").value("春季促销"));
    }

    @Test
    void missingCampaignReturnsBusinessError() throws Exception {
        mvc.perform(get(BASE + "/999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));
        mvc.perform(put(BASE + "/999").contentType(MediaType.APPLICATION_JSON).content("""
                        {"name":"不存在","status":"ENDED"}
                        """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"name\":\"  \"}",
            "{\"name\":\"test\",\"status\":\"INVALID\"}",
            "{\"name\":\"test\",\"startAt\":\"2026-05-02T00:00:00\",\"endAt\":\"2026-05-01T00:00:00\"}"
    })
    void rejectsInvalidCreate(String body) throws Exception {
        mvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(get(BASE)).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void rejectsInvalidIdAndIncompleteUpdate() throws Exception {
        mvc.perform(get(BASE + "/0")).andExpect(status().isBadRequest());
        mvc.perform(put(BASE + "/1").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"test\"}"))
                .andExpect(status().isBadRequest());
    }
}
