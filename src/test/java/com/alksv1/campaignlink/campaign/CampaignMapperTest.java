package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:campaign_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class CampaignMapperTest {

    @Autowired
    private CampaignMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void insertsAndReadsCampaignByGeneratedId() {
        Campaign campaign = new Campaign();
        campaign.setName("春季活动");
        campaign.setStatus("ACTIVE");
        campaign.setStartAt(LocalDateTime.of(2026, 3, 1, 9, 0, 0, 123_000_000));
        campaign.setEndAt(campaign.getStartAt().plusDays(7));

        assertThat(mapper.insert(campaign)).isEqualTo(1);
        assertThat(campaign.getId()).isPositive();
        assertThat(jdbc.queryForObject("SELECT name FROM campaign WHERE id = ?", String.class, campaign.getId()))
                .isEqualTo(campaign.getName());

        Campaign draft = new Campaign();
        draft.setName("待定活动");
        assertThat(mapper.insert(draft)).isEqualTo(1);
        assertThat(draft.getId()).isPositive().isNotEqualTo(campaign.getId());

        Campaign saved = mapper.selectById(campaign.getId());
        assertThat(saved.getId()).isEqualTo(campaign.getId());
        assertThat(saved.getName()).isEqualTo(campaign.getName());
        assertThat(saved.getStatus()).isEqualTo(campaign.getStatus());
        assertThat(saved.getStartAt()).isEqualTo(campaign.getStartAt());
        assertThat(saved.getEndAt()).isEqualTo(campaign.getEndAt());
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();

        Campaign savedDraft = mapper.selectById(draft.getId());
        assertThat(savedDraft.getStatus()).isEqualTo("DRAFT");
        assertThat(savedDraft.getStartAt()).isNull();
        assertThat(savedDraft.getEndAt()).isNull();
        assertThat(mapper.selectById(-1L)).isNull();
    }

    @Test
    void selectsPageOrderedByIdDescAndCountsWithOptionalStatusFilter() {
        long id1 = insertCampaign("活动-1", "DRAFT");
        long id2 = insertCampaign("活动-2", "ACTIVE");
        long id3 = insertCampaign("活动-3", "ACTIVE");
        long id4 = insertCampaign("活动-4", "PAUSED");
        long id5 = insertCampaign("活动-5", "ACTIVE");
        long id6 = insertCampaign("活动-6", "BANNED");

        assertThat(mapper.countByStatus(null)).isEqualTo(6L);
        assertThat(mapper.countByStatus("ACTIVE")).isEqualTo(3L);
        assertThat(mapper.countByStatus("DRAFT")).isEqualTo(1L);
        assertThat(mapper.countByStatus("BANNED")).isEqualTo(1L);
        assertThat(mapper.countByStatus("ENDED")).isEqualTo(0L);

        List<Campaign> page1 = mapper.selectPage(null, 2, 0);
        assertThat(page1).extracting(Campaign::getId).containsExactly(id6, id5);

        List<Campaign> page2 = mapper.selectPage(null, 2, 2);
        assertThat(page2).extracting(Campaign::getId).containsExactly(id4, id3);

        List<Campaign> page3 = mapper.selectPage(null, 2, 4);
        assertThat(page3).extracting(Campaign::getId).containsExactly(id2, id1);

        assertThat(mapper.selectPage(null, 2, 6)).isEmpty();

        List<Campaign> activePage1 = mapper.selectPage("ACTIVE", 2, 0);
        assertThat(activePage1).extracting(Campaign::getId).containsExactly(id5, id3);

        List<Campaign> activePage2 = mapper.selectPage("ACTIVE", 2, 2);
        assertThat(activePage2).extracting(Campaign::getId).containsExactly(id2);

        assertThat(mapper.selectPage("ENDED", 20, 0)).isEmpty();
    }

    private long insertCampaign(String name, String status) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        mapper.insert(campaign);
        return campaign.getId();
    }
}
