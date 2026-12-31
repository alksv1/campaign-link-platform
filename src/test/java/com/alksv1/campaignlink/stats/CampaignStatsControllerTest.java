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
