package com.alksv1.campaignlink.campaign;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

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
}
