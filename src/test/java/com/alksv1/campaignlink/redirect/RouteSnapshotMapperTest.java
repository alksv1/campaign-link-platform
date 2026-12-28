package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:route_snapshot_mapper;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
@Transactional
class RouteSnapshotMapperTest {

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private RouteSnapshotMapper routeSnapshotMapper;

    @Test
    void selectsExactRouteSnapshotFieldsWithAndWithoutCampaignTimeWindow() {
        LocalDateTime startAt = LocalDateTime.of(2026, 6, 1, 10, 30, 45);
        LocalDateTime endAt = LocalDateTime.of(2026, 6, 30, 23, 59, 59);
        long boundedCampaignId = insertCampaign("限时推广活动", "ACTIVE", startAt, endAt);
        long boundedLinkId = insertTrackingLink(
                boundedCampaignId,
                "douyin",
                "JoinWin1",
                "https://example.com/campaign/618?utm_source=douyin",
                "PAUSED"
        );

        RouteSnapshot bounded = routeSnapshotMapper.selectByShortCode("JoinWin1");
        assertThat(bounded).isEqualTo(new RouteSnapshot(
                boundedCampaignId,
                boundedLinkId,
                "JoinWin1",
                "douyin",
                "https://example.com/campaign/618?utm_source=douyin",
                "PAUSED",
                "ACTIVE",
                startAt,
                endAt
        ));

        long unboundedCampaignId = insertCampaign("常驻推广活动", "PAUSED", null, null);
        long unboundedLinkId = insertTrackingLink(
                unboundedCampaignId,
                "wechat",
                "JoinNul1",
                "https://example.com/campaign/always",
                "ACTIVE"
        );

        RouteSnapshot unbounded = routeSnapshotMapper.selectByShortCode("JoinNul1");
        assertThat(unbounded).isEqualTo(new RouteSnapshot(
                unboundedCampaignId,
                unboundedLinkId,
                "JoinNul1",
                "wechat",
                "https://example.com/campaign/always",
                "ACTIVE",
                "PAUSED",
                null,
                null
        ));
    }

    @Test
    void matchesShortCodeCaseSensitivelyAndReturnsNullWhenMissing() {
        long campaignA = insertCampaign("大小写活动A", "ACTIVE", null, null);
        long campaignB = insertCampaign("大小写活动B", "ENDED", null, null);
        long upperLinkId = insertTrackingLink(campaignA, "wechat", "AbCd1234", "https://example.com/upper", "ACTIVE");
        long lowerLinkId = insertTrackingLink(campaignB, "weibo", "abcd1234", "https://example.com/lower", "DISABLED");

        RouteSnapshot upper = routeSnapshotMapper.selectByShortCode("AbCd1234");
        assertThat(upper).isEqualTo(new RouteSnapshot(
                campaignA, upperLinkId, "AbCd1234", "wechat", "https://example.com/upper", "ACTIVE", "ACTIVE", null, null
        ));

        RouteSnapshot lower = routeSnapshotMapper.selectByShortCode("abcd1234");
        assertThat(lower).isEqualTo(new RouteSnapshot(
                campaignB, lowerLinkId, "abcd1234", "weibo", "https://example.com/lower", "DISABLED", "ENDED", null, null
        ));

        assertThat(routeSnapshotMapper.selectByShortCode("ABCD1234")).isNull();
        assertThat(routeSnapshotMapper.selectByShortCode("Missing1")).isNull();
    }

    private long insertCampaign(String name, String status, LocalDateTime startAt, LocalDateTime endAt) {
        Campaign campaign = new Campaign();
        campaign.setName(name);
        campaign.setStatus(status);
        campaign.setStartAt(startAt);
        campaign.setEndAt(endAt);
        campaignMapper.insert(campaign);
        return campaign.getId();
    }

    private long insertTrackingLink(long campaignId, String channel, String shortCode, String targetUrl, String status) {
        TrackingLink link = new TrackingLink();
        link.setCampaignId(campaignId);
        link.setChannel(channel);
        link.setShortCode(shortCode);
        link.setTargetUrl(targetUrl);
        link.setStatus(status);
        trackingLinkMapper.insert(link);
        return link.getId();
    }
}
