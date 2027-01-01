package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.CampaignLinksResponse.LinkClickStats;
import com.alksv1.campaignlink.stats.dto.ChannelClickStats;
import com.alksv1.campaignlink.stats.entity.ClickEvent;
import com.alksv1.campaignlink.stats.mapper.CampaignStatsReadMapper;
import com.alksv1.campaignlink.stats.mapper.ClickBatchDedupMapper;
import com.alksv1.campaignlink.stats.mapper.ClickEventMapper;
import com.alksv1.campaignlink.stats.mapper.ClickStatsMinuteMapper;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:click_stats_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class ClickStatsMapperTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ClickBatchDedupMapper clickBatchDedupMapper;

    @Autowired
    private ClickStatsMinuteMapper clickStatsMinuteMapper;

    @Autowired
    private ClickEventMapper clickEventMapper;

    @Autowired
    private CampaignStatsReadMapper readMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void appliesV4MigrationAndDeduplicatesBatchIdsViaInsertIgnore() {
        Integer v4Applied = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM \"flyway_schema_history\" WHERE \"version\" = '4' AND \"success\" = TRUE",
                Integer.class
        );
        assertThat(v4Applied).isEqualTo(1);

        assertThat(clickBatchDedupMapper.insertIgnore("batch-dedup-001", 3, 42L)).isEqualTo(1);
        assertThat(clickBatchDedupMapper.insertIgnore("batch-dedup-001", 5, 99L)).isZero();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT batch_id, item_count, total_clicks, processed_at FROM click_batch_dedup WHERE batch_id = ?",
                "batch-dedup-001"
        );
        assertThat(row.get("BATCH_ID")).isEqualTo("batch-dedup-001");
        assertThat(((Number) row.get("ITEM_COUNT")).intValue()).isEqualTo(3);
        assertThat(((Number) row.get("TOTAL_CLICKS")).longValue()).isEqualTo(42L);
        assertThat(row.get("PROCESSED_AT")).isNotNull();
    }

    @Test
    void batchUpsertsAccumulateMatchingBucketsAndAggregateByCampaignAndChannel() {
        long campaignId = createCampaign("分钟聚合映射测试活动");
        long otherCampaignId = createCampaign("隔离活动");

        assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isZero();
        assertThat(clickStatsMinuteMapper.sumChannelClicksByCampaignId(campaignId)).isEmpty();

        TrackingLink wechatLink1 = createTrackingLink(campaignId, "wechat", "MinWx001");
        TrackingLink wechatLink2 = createTrackingLink(campaignId, "wechat", "MinWx002");
        TrackingLink douyinLink = createTrackingLink(campaignId, "douyin", "MinDy001");
        TrackingLink weiboLink = createTrackingLink(campaignId, "weibo", "MinWb001");
        TrackingLink otherLink = createTrackingLink(otherCampaignId, "wechat", "MinOt001");

        LocalDateTime minute1 = LocalDateTime.of(2026, 6, 15, 10, 1, 0);
        LocalDateTime minute2 = LocalDateTime.of(2026, 6, 15, 10, 2, 0);

        clickStatsMinuteMapper.batchUpsert(List.of(
                new ClickStatsBucket(campaignId, wechatLink1.getId(), "wechat", minute1, "MOBILE", "WECHAT", 4L),
                new ClickStatsBucket(campaignId, wechatLink2.getId(), "wechat", minute1, "DESKTOP", "CHROME", 2L),
                new ClickStatsBucket(campaignId, douyinLink.getId(), "douyin", minute1, "MOBILE", "DOUYIN", 5L),
                new ClickStatsBucket(campaignId, weiboLink.getId(), "weibo", minute2, "MOBILE", "SAFARI", 5L),
                new ClickStatsBucket(otherCampaignId, otherLink.getId(), "wechat", minute1, "UNKNOWN", "UNKNOWN", 9L)
        ));

        // 再次 UPSERT 命中唯一键应累加 click_count，新分钟桶应新增独立行
        clickStatsMinuteMapper.batchUpsert(List.of(
                new ClickStatsBucket(campaignId, wechatLink1.getId(), "wechat", minute1, "MOBILE", "WECHAT", 6L),
                new ClickStatsBucket(campaignId, wechatLink1.getId(), "wechat", minute2, "MOBILE", "WECHAT", 1L)
        ));

        Long accumulatedCount = jdbcTemplate.queryForObject(
                "SELECT click_count FROM click_stats_minute WHERE campaign_id = ? AND tracking_link_id = ? AND stat_minute = ? AND device_type = ? AND browser_type = ?",
                Long.class,
                campaignId, wechatLink1.getId(), minute1, "MOBILE", "WECHAT"
        );
        assertThat(accumulatedCount).isEqualTo(10L);

        Integer bucketRowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM click_stats_minute WHERE campaign_id = ?",
                Integer.class,
                campaignId
        );
        assertThat(bucketRowCount).isEqualTo(5);

        assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(campaignId)).isEqualTo(23L);
        assertThat(clickStatsMinuteMapper.sumTotalClicksByCampaignId(otherCampaignId)).isEqualTo(9L);

        List<ChannelClickStats> channelStats = clickStatsMinuteMapper.sumChannelClicksByCampaignId(campaignId);
        assertThat(channelStats).containsExactly(
                new ChannelClickStats("wechat", 13L),
                new ChannelClickStats("douyin", 5L),
                new ChannelClickStats("weibo", 5L)
        );
    }

    @Test
    void enforcesForeignKeysOnClickStatsMinute() {
        long campaignId = createCampaign("外键约束活动");
        TrackingLink link = createTrackingLink(campaignId, "wechat", "MinFk001");
        LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 11, 0, 0);

        assertThatThrownBy(() -> clickStatsMinuteMapper.batchUpsert(List.of(
                new ClickStatsBucket(999_999L, link.getId(), "wechat", minute, "MOBILE", "CHROME", 1L)
        ))).isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> clickStatsMinuteMapper.batchUpsert(List.of(
                new ClickStatsBucket(campaignId, 999_999L, "wechat", minute, "MOBILE", "CHROME", 1L)
        ))).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void aggregatesEachSourceBeforeJoiningLinksAndBreaksTiesById() {
        long campaignId = createCampaign("按短链汇总");
        TrackingLink unused = createTrackingLink(campaignId, "mail", "Link0001");
        TrackingLink both = createTrackingLink(campaignId, "mail", "Link0002");
        TrackingLink async = createTrackingLink(campaignId, "mail", "Link0003");
        TrackingLink other = createTrackingLink(createCampaign("隔离活动"), "mail", "Link0004");
        LocalDateTime minute = LocalDateTime.parse("2026-06-16T09:00:00");
        for (TrackingLink link : List.of(both, both, other)) {
            ClickEvent event = new ClickEvent();
            event.setCampaignId(link.getCampaignId());
            event.setTrackingLinkId(link.getId());
            event.setChannel(link.getChannel());
            event.setShortCode(link.getShortCode());
            clickEventMapper.insert(event);
        }
        clickStatsMinuteMapper.batchUpsert(List.of(
                new ClickStatsBucket(campaignId, both.getId(), "mail", minute, null, null, 3),
                new ClickStatsBucket(campaignId, both.getId(), "mail", minute.plusMinutes(1), null, null, 4),
                new ClickStatsBucket(campaignId, async.getId(), "mail", minute, null, null, 9),
                new ClickStatsBucket(other.getCampaignId(), other.getId(), "mail", minute, null, null, 20)
        ));

        List<LinkClickStats> rows = readMapper.selectLinkStats(campaignId);

        assertThat(rows).extracting(LinkClickStats::trackingLinkId)
                .containsExactly(both.getId(), async.getId(), unused.getId());
        assertThat(rows).extracting(LinkClickStats::clicks).containsExactly(9L, 9L, 0L);
    }

    private long createCampaign(String name) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private TrackingLink createTrackingLink(long campaignId, String channel, String shortCode) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl("https://example.com/" + channel + "/" + shortCode);
        link.setStatus("ACTIVE");
        trackingLinkMapper.insert(link);
        return link;
    }
}
