package com.alksv1.campaignlink.stats;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.model.ClickStatsBatch;
import com.alksv1.campaignlink.stats.model.ClickStatsBucket;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.stats.service.ClickStatsBatchService;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:campaign_stats_controller;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.stats.async.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class CampaignStatsControllerTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private ClickEventRecorder clickEventRecorder;

    @Autowired
    private ClickStatsBatchService clickStatsBatchService;

    @Test
    void returnsZeroTotalClicksAndEmptyChannelStatsWhenCampaignHasNoClicks() throws Exception {
        long campaignId = createCampaign("暂无点击活动");

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.channelStats").isArray())
                .andExpect(jsonPath("$.channelStats").isEmpty());
    }

    @Test
    void returnsTotalClicksAndSortedChannelDistributionAcrossMultipleChannels() throws Exception {
        long campaignId = createCampaign("大促统计活动");
        long otherCampaignId = createCampaign("隔离对照活动");

        TrackingLink wechatLink1 = createTrackingLink(campaignId, "wechat", "StWx0001");
        TrackingLink wechatLink2 = createTrackingLink(campaignId, "wechat", "StWx0002");
        TrackingLink weiboLink = createTrackingLink(campaignId, "weibo", "StWb0001");
        TrackingLink douyinLink = createTrackingLink(campaignId, "douyin", "StDy0001");
        TrackingLink otherLink = createTrackingLink(otherCampaignId, "wechat", "StOt0001");

        recordClick(wechatLink1, "https://ref.example.com/" + "x".repeat(600), "UA-" + "y".repeat(600), "10.0.0.1");
        recordClick(wechatLink1, "https://ref.example.com/2", "Mozilla/5.0", "10.0.0.2");
        recordClick(wechatLink2, null, null, null);
        recordClick(weiboLink, null, "WeiboApp", "10.0.0.3");
        recordClick(weiboLink, null, "WeiboApp", "10.0.0.4");
        recordClick(douyinLink, null, "DouyinApp", "10.0.0.5");
        recordClick(douyinLink, null, "DouyinApp", "10.0.0.6");
        recordClick(otherLink, null, "OtherApp", "10.0.0.7");

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(7))
                .andExpect(jsonPath("$.channelStats.length()").value(3))
                .andExpect(jsonPath("$.channelStats[0].channel").value("wechat"))
                .andExpect(jsonPath("$.channelStats[0].clicks").value(3))
                .andExpect(jsonPath("$.channelStats[1].channel").value("douyin"))
                .andExpect(jsonPath("$.channelStats[1].clicks").value(2))
                .andExpect(jsonPath("$.channelStats[2].channel").value("weibo"))
                .andExpect(jsonPath("$.channelStats[2].clicks").value(2));
    }

    @Test
    void mergesLegacyClickEventsAndMinuteAggregatedStatsInHttpResponse() throws Exception {
        long campaignId = createCampaign("双源统计合并活动");
        TrackingLink wechatLink = createTrackingLink(campaignId, "wechat", "StMgWx01");
        TrackingLink weiboLink = createTrackingLink(campaignId, "weibo", "StMgWb01");
        TrackingLink douyinLink = createTrackingLink(campaignId, "douyin", "StMgDy01");
        TrackingLink bilibiliLink = createTrackingLink(campaignId, "bilibili", "StMgBl01");

        // 历史明细表 click_event：wechat=2, weibo=3
        recordClick(wechatLink, null, "MicroMessenger/8.0", "10.0.0.1");
        recordClick(wechatLink, null, "MicroMessenger/8.0", "10.0.0.2");
        recordClick(weiboLink, null, "WeiboApp", "10.0.0.3");
        recordClick(weiboLink, null, "WeiboApp", "10.0.0.4");
        recordClick(weiboLink, null, "WeiboApp", "10.0.0.5");

        // 新分钟聚合表 click_stats_minute：wechat=+4(=6), douyin=+3, bilibili=+3
        LocalDateTime minute = LocalDateTime.of(2026, 6, 15, 16, 0, 0);
        clickStatsBatchService.persistBatch(new ClickStatsBatch("ctrl-dual-source-001", List.of(
                new ClickStatsBucket(campaignId, wechatLink.getId(), "wechat", minute, "MOBILE", "WECHAT", 4L),
                new ClickStatsBucket(campaignId, douyinLink.getId(), "douyin", minute, "MOBILE", "DOUYIN", 3L),
                new ClickStatsBucket(campaignId, bilibiliLink.getId(), "bilibili", minute, "DESKTOP", "CHROME", 3L)
        )));

        mvc.perform(get("/api/campaigns/{campaignId}/stats", campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(15))
                .andExpect(jsonPath("$.channelStats.length()").value(4))
                .andExpect(jsonPath("$.channelStats[0].channel").value("wechat"))
                .andExpect(jsonPath("$.channelStats[0].clicks").value(6))
                .andExpect(jsonPath("$.channelStats[1].channel").value("bilibili"))
                .andExpect(jsonPath("$.channelStats[1].clicks").value(3))
                .andExpect(jsonPath("$.channelStats[2].channel").value("douyin"))
                .andExpect(jsonPath("$.channelStats[2].clicks").value(3))
                .andExpect(jsonPath("$.channelStats[3].channel").value("weibo"))
                .andExpect(jsonPath("$.channelStats[3].clicks").value(3));
    }

    @Test
    void returnsNotFoundProblemDetailWhenCampaignDoesNotExist() throws Exception {
        mvc.perform(get("/api/campaigns/999/stats"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value(containsString("999")));
    }

    @Test
    void rejectsNonPositiveCampaignId() throws Exception {
        mvc.perform(get("/api/campaigns/0/stats"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void mergesMinuteAndHourBucketsAcrossMidnightWithAnExclusiveEnd() throws Exception {
        long campaignId = createCampaign("跨日趋势");
        TrackingLink link = createTrackingLink(campaignId, "WeChat", "Trend001");
        TrackingLink sibling = createTrackingLink(campaignId, "wechat", "Trend002");
        LocalDateTime start = LocalDateTime.parse("2026-06-15T23:58:00");
        LocalDateTime end = start.plusMinutes(3);
        recordAt(link, start.minusSeconds(1), null);
        recordAt(link, start, null);
        recordAt(link, start.plusMinutes(1).plusSeconds(59), null);
        recordAt(link, end, null);
        recordAt(sibling, start, null);
        clickStatsBatchService.persistBatch(new ClickStatsBatch("trend-buckets", List.of(
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start.minusMinutes(1), null, null, 12),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start, null, null, 3),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start.plusMinutes(1), null, null, 1),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start.plusMinutes(2), null, null, 5),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", end, null, null, 12),
                new ClickStatsBucket(campaignId, sibling.getId(), "wechat", start, null, null, 12)
        )));

        String path = "/api/campaigns/{campaignId}/stats/trend";
        mvc.perform(get(path, campaignId).param("from", start.toString()).param("to", end.toString())
                        .param("channel", " wechat ").param("trackingLinkId", link.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.from").value("2026-06-15T23:58:00"))
                .andExpect(jsonPath("$.to").value("2026-06-16T00:01:00"))
                .andExpect(jsonPath("$.totalClicks").value(11))
                .andExpect(jsonPath("$.points.length()").value(3))
                .andExpect(jsonPath("$.points[0].bucketStart").value("2026-06-15T23:58:00"))
                .andExpect(jsonPath("$.points[0].clicks").value(4))
                .andExpect(jsonPath("$.points[1].clicks").value(2))
                .andExpect(jsonPath("$.points[2].clicks").value(5));

        mvc.perform(get(path, campaignId).param("from", start.toString()).param("to", end.toString())
                        .param("granularity", "HOUR").param("trackingLinkId", link.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.granularity").value("HOUR"))
                .andExpect(jsonPath("$.totalClicks").value(11))
                .andExpect(jsonPath("$.points.length()").value(2))
                .andExpect(jsonPath("$.points[0].bucketStart").value("2026-06-15T23:00:00"))
                .andExpect(jsonPath("$.points[0].clicks").value(6))
                .andExpect(jsonPath("$.points[1].bucketStart").value("2026-06-16T00:00:00"))
                .andExpect(jsonPath("$.points[1].clicks").value(5));
    }

    @Test
    void parsesLegacyAgentsAndMergesThemWithFilteredMinuteDimensions() throws Exception {
        long campaignId = createCampaign("终端分布");
        TrackingLink link = createTrackingLink(campaignId, "WeChat", "Break001");
        TrackingLink other = createTrackingLink(campaignId, "Other", "Break002");
        LocalDateTime start = LocalDateTime.parse("2026-06-15T10:00:00");
        LocalDateTime end = start.plusHours(1);
        recordAt(link, start, "iPhone Safari/1");
        recordAt(link, start.plusSeconds(10), "iPhone Safari/1");
        recordAt(link, start, null);
        recordAt(link, start, " ");
        recordAt(link, end, "curl/1");
        recordAt(other, start, "curl/1");
        clickStatsBatchService.persistBatch(new ClickStatsBatch("breakdown-dimensions", List.of(
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start, "MOBILE", "SAFARI", 3),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", start, "DESKTOP", "CHROME", 2),
                new ClickStatsBucket(campaignId, other.getId(), "Other", start, "BOT", "CURL", 12),
                new ClickStatsBucket(campaignId, link.getId(), "WECHAT", end, "BOT", "CURL", 12)
        )));

        String path = "/api/campaigns/{campaignId}/stats/breakdown";
        mvc.perform(get(path, campaignId).param("from", start.toString()).param("to", end.toString())
                        .param("channel", " wEcHaT "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(9))
                .andExpect(jsonPath("$.deviceStats.length()").value(3))
                .andExpect(jsonPath("$.deviceStats[0].deviceType").value("MOBILE"))
                .andExpect(jsonPath("$.deviceStats[0].clicks").value(5))
                .andExpect(jsonPath("$.deviceStats[1].deviceType").value("DESKTOP"))
                .andExpect(jsonPath("$.deviceStats[2].deviceType").value("UNKNOWN"))
                .andExpect(jsonPath("$.deviceStats[2].clicks").value(2))
                .andExpect(jsonPath("$.browserStats.length()").value(3))
                .andExpect(jsonPath("$.browserStats[0].browserType").value("SAFARI"))
                .andExpect(jsonPath("$.browserStats[0].clicks").value(5))
                .andExpect(jsonPath("$.browserStats[1].browserType").value("CHROME"))
                .andExpect(jsonPath("$.browserStats[2].browserType").value("UNKNOWN"));
        mvc.perform(get(path, campaignId).param("from", start.toString()).param("to", end.toString())
                        .param("channel", "wechat").param("trackingLinkId", other.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.deviceStats").isEmpty())
                .andExpect(jsonPath("$.browserStats").isEmpty());
    }

    @Test
    void returnsEmptyAndZeroClickLinksWithMetadata() throws Exception {
        long campaignId = createCampaign("短链分布");
        String path = "/api/campaigns/{campaignId}/stats/links";
        mvc.perform(get(path, campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalClicks").value(0))
                .andExpect(jsonPath("$.links").isEmpty());

        createTrackingLink(campaignId, "mail", "Links001");
        TrackingLink active = createTrackingLink(campaignId, "mail", "Links002");
        recordClick(active, null, null, null);
        mvc.perform(get(path, campaignId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.campaignId").value(campaignId))
                .andExpect(jsonPath("$.totalClicks").value(1))
                .andExpect(jsonPath("$.links.length()").value(2))
                .andExpect(jsonPath("$.links[0].trackingLinkId").value(active.getId()))
                .andExpect(jsonPath("$.links[0].shortCode").value("Links002"))
                .andExpect(jsonPath("$.links[0].channel").value("mail"))
                .andExpect(jsonPath("$.links[0].targetUrl").value(active.getTargetUrl()))
                .andExpect(jsonPath("$.links[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.links[0].clicks").value(1))
                .andExpect(jsonPath("$.links[1].clicks").value(0));
    }

    @Test
    void documentsDimensionEndpointsAndWindowLimits() throws Exception {
        String path = "$.paths['/api/campaigns/{campaignId}/stats/";
        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(path + "trend'].get.description").value(containsString("Asia/Shanghai")))
                .andExpect(jsonPath(path + "trend'].get.description").value(containsString("24 小时")))
                .andExpect(jsonPath(path + "links'].get.responses['404']").exists())
                .andExpect(jsonPath(path + "breakdown'].get.description").value(containsString("90 天")))
                .andExpect(jsonPath("$.components.schemas.CampaignTrendResponse.properties.points").exists())
                .andExpect(jsonPath("$.components.schemas.CampaignLinksResponse.properties.links").exists())
                .andExpect(jsonPath("$.components.schemas.CampaignBreakdownResponse.properties.deviceStats").exists());
    }

    private void recordAt(TrackingLink link, LocalDateTime clickedAt, String userAgent) {
        clickEventRecorder.record(new ClickEventRecordCommand(link.getCampaignId(), link.getId(), link.getShortCode(),
                link.getChannel(), null, userAgent, null, clickedAt));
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

    private void recordClick(TrackingLink link, String referer, String userAgent, String clientIp) {
        clickEventRecorder.record(new ClickEventRecordCommand(
                link.getCampaignId(),
                link.getId(),
                link.getShortCode(),
                link.getChannel(),
                referer,
                userAgent,
                clientIp
        ));
    }
}
