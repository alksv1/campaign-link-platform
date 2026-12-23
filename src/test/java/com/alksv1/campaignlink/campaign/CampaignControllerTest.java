package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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

    @Autowired
    private CampaignMapper campaignMapper;

    @Test
    void createsReadsUpdatesAndListsCampaigns() throws Exception {
        mvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.totalPages").value(0));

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
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].name").value("夏季活动"))
                .andExpect(jsonPath("$.items[0].status").value("PAUSED"))
                .andExpect(jsonPath("$.items[1].name").value("春季促销"));
    }

    @Test
    void paginatesCampaignsWithDefaultAndCustomPageSize() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= 21; i++) {
            ids.add(insertCampaign("活动-" + i, i % 2 == 0 ? "ACTIVE" : "DRAFT"));
        }

        mvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(20))
                .andExpect(jsonPath("$.items[0].id").value(ids.get(20)))
                .andExpect(jsonPath("$.items[19].id").value(ids.get(1)));

        mvc.perform(get(BASE).param("page", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(ids.get(0)));

        mvc.perform(get(BASE).param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(11))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(ids.get(20)))
                .andExpect(jsonPath("$.items[1].id").value(ids.get(19)));

        mvc.perform(get(BASE).param("page", "2").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(11))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(ids.get(18)))
                .andExpect(jsonPath("$.items[1].id").value(ids.get(17)));

        mvc.perform(get(BASE).param("page", "12").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(12))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(11))
                .andExpect(jsonPath("$.items").isEmpty());

        mvc.perform(get(BASE).param("page", String.valueOf(Integer.MAX_VALUE)).param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(Integer.MAX_VALUE))
                .andExpect(jsonPath("$.size").value(100))
                .andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void filtersCampaignsByStatusWithPagination() throws Exception {
        long active1 = insertCampaign("活跃-1", "ACTIVE");
        insertCampaign("草稿-1", "DRAFT");
        long active2 = insertCampaign("活跃-2", "ACTIVE");
        insertCampaign("暂停-1", "PAUSED");
        long active3 = insertCampaign("活跃-3", "ACTIVE");
        long banned1 = insertCampaign("封禁-1", "BANNED");

        mvc.perform(get(BASE).param("status", "ACTIVE").param("page", "1").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value(active3))
                .andExpect(jsonPath("$.items[1].id").value(active2));

        mvc.perform(get(BASE).param("status", "ACTIVE").param("page", "2").param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.totalPages").value(2))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(active1));

        mvc.perform(get(BASE).param("status", "BANNED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(banned1))
                .andExpect(jsonPath("$.items[0].status").value("BANNED"));

        mvc.perform(get(BASE).param("status", "ENDED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.totalPages").value(0))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "page, 0",
            "page, -1",
            "size, 0",
            "size, -5",
            "size, 101",
            "status, INVALID",
            "status, active",
            "status, ''"
    })
    void rejectsInvalidPaginationAndStatusQueryParameters(String paramName, String paramValue) throws Exception {
        mvc.perform(get(BASE).param(paramName, paramValue))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors." + paramName).isNotEmpty());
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
        mvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void rejectsInvalidIdAndIncompleteUpdate() throws Exception {
        mvc.perform(get(BASE + "/0")).andExpect(status().isBadRequest());
        mvc.perform(put(BASE + "/1").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"test\"}"))
                .andExpect(status().isBadRequest());
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }
}
