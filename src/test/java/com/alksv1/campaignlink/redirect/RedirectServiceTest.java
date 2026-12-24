package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.entity.Campaign;
import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.campaign.mapper.CampaignMapper;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.entity.TrackingLink;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.mapper.TrackingLinkMapper;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_service;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.l1.enabled=false",
        "campaign-link.cache.l2.enabled=false",
        "campaign-link.cache.lock.enabled=false"
})
@Transactional
class RedirectServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDateTime FIXED_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW.atZone(ZONE).toInstant(), ZONE);

    @Autowired
    private CampaignMapper campaignMapper;

    @Autowired
    private TrackingLinkMapper trackingLinkMapper;

    @Autowired
    private TrackingLinkService trackingLinkService;

    @Autowired
    private CampaignService campaignService;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private RedisRouteCache redisRouteCache;

    @Autowired
    private RouteSingleflight routeSingleflight;

    @Autowired
    private RouteDistributedLock routeDistributedLock;

    @Autowired
    private RedirectService springRedirectService;

    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        redirectService = new RedirectServiceImpl(
                trackingLinkService,
                campaignService,
                localRouteCache,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                FIXED_CLOCK
        );
    }

    @Test
    void resolvesActiveLinkWithinCampaignTimeWindowIncludingBoundaries() {
        long campaignId = insertCampaign("有效期内活动", "ACTIVE", FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1));
        long linkId = insertTrackingLink(campaignId, "wechat", "ActWin01", "https://example.com/in-window", "ACTIVE");

        RedirectTarget target = redirectService.resolve("ActWin01");
        assertThat(target.campaignId()).isEqualTo(campaignId);
        assertThat(target.trackingLinkId()).isEqualTo(linkId);
        assertThat(target.shortCode()).isEqualTo("ActWin01");
        assertThat(target.channel()).isEqualTo("wechat");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/in-window");

        long startBoundaryCampaign = insertCampaign("开始边界活动", "ACTIVE", FIXED_NOW, FIXED_NOW.plusDays(1));
        insertTrackingLink(startBoundaryCampaign, "douyin", "StartB01", "https://example.com/start-boundary", "ACTIVE");
        assertThat(redirectService.resolve("StartB01").targetUrl()).isEqualTo("https://example.com/start-boundary");

        long endBoundaryCampaign = insertCampaign("结束边界活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW);
        insertTrackingLink(endBoundaryCampaign, "weibo", "EndBnd01", "https://example.com/end-boundary", "ACTIVE");
        assertThat(redirectService.resolve("EndBnd01").targetUrl()).isEqualTo("https://example.com/end-boundary");
    }

    @Test
    void resolvesActiveLinkWhenCampaignHasNoTimeWindowLimits() {
        long campaignId = insertCampaign("无限期活动", "ACTIVE", null, null);
        long linkId = insertTrackingLink(campaignId, "email", "NoLim001", "https://example.com/no-limit", "ACTIVE");

        RedirectTarget target = springRedirectService.resolve("NoLim001");
        assertThat(target.campaignId()).isEqualTo(campaignId);
        assertThat(target.trackingLinkId()).isEqualTo(linkId);
        assertThat(target.shortCode()).isEqualTo("NoLim001");
        assertThat(target.channel()).isEqualTo("email");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/no-limit");
    }

    @Test
    void resolvesShortCodeCaseSensitivelyAndThrowsWhenMissing() {
        long campaignId = insertCampaign("大小写敏感活动", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "AbCd1234", "https://example.com/upper", "ACTIVE");
        insertTrackingLink(campaignId, "douyin", "abcd1234", "https://example.com/lower", "ACTIVE");

        assertThat(redirectService.resolve("AbCd1234").targetUrl()).isEqualTo("https://example.com/upper");
        assertThat(redirectService.resolve("abcd1234").targetUrl()).isEqualTo("https://example.com/lower");

        assertThatThrownBy(() -> redirectService.resolve("ABCD1234"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(TrackingLinkNotFoundException.class);
    }

    @Test
    void throwsCampaignNotFoundWhenOwningCampaignIsMissing() {
        TrackingLinkService mockedTrackingLinkService = mock(TrackingLinkService.class);
        CampaignService mockedCampaignService = mock(CampaignService.class);
        TrackingLinkResponse orphanLink = new TrackingLinkResponse(
                10L, 999L, "wechat", "Orphan01", "https://example.com/orphan", "ACTIVE", FIXED_NOW, FIXED_NOW
        );
        when(mockedTrackingLinkService.getByShortCode("Orphan01")).thenReturn(orphanLink);
        when(mockedCampaignService.getById(999L)).thenThrow(new CampaignNotFoundException(999L));

        RedirectService isolatedService = new RedirectServiceImpl(
                mockedTrackingLinkService,
                mockedCampaignService,
                localRouteCache,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                FIXED_CLOCK
        );

        assertThatThrownBy(() -> isolatedService.resolve("Orphan01"))
                .isInstanceOf(CampaignNotFoundException.class)
                .hasMessageContaining("999");
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, TRACKING_LINK_NOT_ACTIVE",
            "PAUSED, TRACKING_LINK_PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED"
    })
    void throwsRedirectUnavailableWhenTrackingLinkIsNotActive(String linkStatus, String expectedCode) {
        long campaignId = insertCampaign("活动正常", "ACTIVE", null, null);
        insertTrackingLink(campaignId, "wechat", "LinkSt01", "https://example.com/blocked", linkStatus);

        assertThatThrownBy(() -> redirectService.resolve("LinkSt01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo(expectedCode);
                    assertThat(unavailable.getMessage()).contains(linkStatus);
                });
    }

    @ParameterizedTest
    @CsvSource({
            "DRAFT, CAMPAIGN_NOT_ACTIVE",
            "PAUSED, CAMPAIGN_PAUSED",
            "ENDED, CAMPAIGN_ENDED",
            "BANNED, CAMPAIGN_BANNED"
    })
    void throwsRedirectUnavailableWhenCampaignIsNotActive(String campaignStatus, String expectedCode) {
        long campaignId = insertCampaign("活动不可用", campaignStatus, null, null);
        insertTrackingLink(campaignId, "wechat", "CampSt01", "https://example.com/blocked", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("CampSt01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo(expectedCode);
                    assertThat(unavailable.getMessage()).contains(campaignStatus);
                });
    }

    @Test
    void throwsRedirectUnavailableWhenCampaignHasNotStartedOrHasExpired() {
        long futureCampaign = insertCampaign("未开始活动", "ACTIVE", FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1));
        insertTrackingLink(futureCampaign, "wechat", "Future01", "https://example.com/future", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("Future01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo("CAMPAIGN_NOT_STARTED");
                });

        long expiredCampaign = insertCampaign("已过期活动", "ACTIVE", FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1));
        insertTrackingLink(expiredCampaign, "wechat", "Expire01", "https://example.com/expired", "ACTIVE");

        assertThatThrownBy(() -> redirectService.resolve("Expire01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo("CAMPAIGN_EXPIRED");
                });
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
