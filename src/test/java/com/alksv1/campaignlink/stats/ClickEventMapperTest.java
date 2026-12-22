package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:click_event_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class ClickEventMapperTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ClickEventMapper clickEventMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void appliesV3MigrationAndInsertsClickEvents() {
        Integer v3Applied = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '3' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v3Applied).isEqualTo(1);

        long campaignId = createCampaign("点击明细测试活动");
        TrackingLink link = createTrackingLink(campaignId, "wechat", "ClkEvt01");

        ClickEvent event = new ClickEvent();
        event.setCampaignId(campaignId);
        event.setTrackingLinkId(link.getId());
        event.setShortCode(link.getShortCode());
        event.setChannel(link.getChannel());
        event.setReferer("https://ref.example.com/article");
        event.setUserAgent("Mozilla/5.0");
        event.setClientIp("203.0.113.10");

        assertThat(clickEventMapper.insert(event)).isEqualTo(1);
        assertThat(event.getId()).isPositive();

        ClickEvent saved = clickEventMapper.selectById(event.getId());
        assertThat(saved).isNotNull();
        assertThat(saved.getCampaignId()).isEqualTo(campaignId);
        assertThat(saved.getTrackingLinkId()).isEqualTo(link.getId());
        assertThat(saved.getShortCode()).isEqualTo("ClkEvt01");
        assertThat(saved.getChannel()).isEqualTo("wechat");
        assertThat(saved.getReferer()).isEqualTo("https://ref.example.com/article");
        assertThat(saved.getUserAgent()).isEqualTo("Mozilla/5.0");
        assertThat(saved.getClientIp()).isEqualTo("203.0.113.10");
        assertThat(saved.getClickedAt()).isNotNull();

        LocalDateTime explicitClickedAt = LocalDateTime.of(2026, 6, 1, 12, 30, 45, 123_000_000);
        ClickEvent minimalEvent = new ClickEvent();
        minimalEvent.setCampaignId(campaignId);
        minimalEvent.setTrackingLinkId(link.getId());
        minimalEvent.setShortCode(link.getShortCode());
        minimalEvent.setChannel(link.getChannel());
        minimalEvent.setClickedAt(explicitClickedAt);

        assertThat(clickEventMapper.insert(minimalEvent)).isEqualTo(1);
        ClickEvent savedMinimal = clickEventMapper.selectById(minimalEvent.getId());
        assertThat(savedMinimal).isNotNull();
        assertThat(savedMinimal.getReferer()).isNull();
        assertThat(savedMinimal.getUserAgent()).isNull();
        assertThat(savedMinimal.getClientIp()).isNull();
        assertThat(savedMinimal.getClickedAt()).isEqualTo(explicitClickedAt);
    }

    @Test
    void countsTotalClicksAndAggregatesByChannelWithStableOrder() {
        long campaignId = createCampaign("多渠道聚合活动");
        long otherCampaignId = createCampaign("其他活动");

        assertThat(clickEventMapper.countByCampaignId(campaignId)).isZero();
        assertThat(clickEventMapper.countGroupByChannel(campaignId)).isEmpty();

        TrackingLink wechatLink1 = createTrackingLink(campaignId, "wechat", "AggWx001");
        TrackingLink wechatLink2 = createTrackingLink(campaignId, "wechat", "AggWx002");
        TrackingLink weiboLink = createTrackingLink(campaignId, "weibo", "AggWb001");
        TrackingLink douyinLink = createTrackingLink(campaignId, "douyin", "AggDy001");
        TrackingLink zhihuLink = createTrackingLink(campaignId, "zhihu", "AggZh001");
        TrackingLink otherLink = createTrackingLink(otherCampaignId, "wechat", "AggOt001");

        insertClick(wechatLink1);
        insertClick(wechatLink1);
        insertClick(wechatLink2);
        insertClick(weiboLink);
        insertClick(weiboLink);
        insertClick(douyinLink);
        insertClick(douyinLink);
        insertClick(zhihuLink);
        insertClick(otherLink);
        insertClick(otherLink);

        assertThat(clickEventMapper.countByCampaignId(campaignId)).isEqualTo(8L);
        assertThat(clickEventMapper.countByCampaignId(otherCampaignId)).isEqualTo(2L);

        List<ChannelClickStats> channelStats = clickEventMapper.countGroupByChannel(campaignId);
        assertThat(channelStats).containsExactly(
                new ChannelClickStats("wechat", 3L),
                new ChannelClickStats("douyin", 2L),
                new ChannelClickStats("weibo", 2L),
                new ChannelClickStats("zhihu", 1L)
        );
    }

    @Test
    void enforcesCampaignAndTrackingLinkForeignKeyConstraints() {
        long campaignId = createCampaign("外键约束活动");
        TrackingLink validLink = createTrackingLink(campaignId, "wechat", "FkLink01");

        ClickEvent invalidCampaignEvent = new ClickEvent();
        invalidCampaignEvent.setCampaignId(999_999L);
        invalidCampaignEvent.setTrackingLinkId(validLink.getId());
        invalidCampaignEvent.setShortCode(validLink.getShortCode());
        invalidCampaignEvent.setChannel(validLink.getChannel());

        assertThatThrownBy(() -> clickEventMapper.insert(invalidCampaignEvent))
                .isInstanceOf(DataIntegrityViolationException.class);

        ClickEvent invalidTrackingLinkEvent = new ClickEvent();
        invalidTrackingLinkEvent.setCampaignId(campaignId);
        invalidTrackingLinkEvent.setTrackingLinkId(999_999L);
        invalidTrackingLinkEvent.setShortCode("Missing1");
        invalidTrackingLinkEvent.setChannel("wechat");

        assertThatThrownBy(() -> clickEventMapper.insert(invalidTrackingLinkEvent))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private long createCampaign(String name) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private TrackingLink createTrackingLink(long campaignId, String channel, String shortCode) {
        TrackingLink trackingLink = new TrackingLink();
        trackingLink.setCampaignId(campaignId);
        trackingLink.setChannel(channel);
        trackingLink.setShortCode(shortCode);
        trackingLink.setTargetUrl("https://example.com/" + channel + "/" + shortCode);
        trackingLink.setStatus("ACTIVE");
        trackingLinkMapper.insert(trackingLink);
        return trackingLink;
    }

    private void insertClick(TrackingLink trackingLink) {
        ClickEvent event = new ClickEvent();
        event.setCampaignId(trackingLink.getCampaignId());
        event.setTrackingLinkId(trackingLink.getId());
        event.setShortCode(trackingLink.getShortCode());
        event.setChannel(trackingLink.getChannel());
        assertThat(clickEventMapper.insert(event)).isEqualTo(1);
    }
}
