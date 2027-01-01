package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:redirect_service;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "campaign-link.cache.bloom.enabled=false",
        "campaign-link.cache.l1.enabled=false",
        "campaign-link.cache.l2.enabled=false"
})
@Transactional
class RedirectServiceTest {

    private static final LocalDateTime FIXED_NOW = RedirectServiceTestSupport.DEFAULT_NOW;
    private static final Clock FIXED_CLOCK = RedirectServiceTestSupport.DEFAULT_CLOCK;

    @Autowired
    private ShortLinkMapper shortLinkMapper;

    @Autowired
    private ShortLinkCoreService shortLinkCoreService;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private RouteBloomFilter routeBloomFilter;

    @Autowired
    private RedisRouteCache redisRouteCache;

    @Autowired
    private RouteSingleflight routeSingleflight;

    @Autowired
    private RouteDbBacksourceLimiter routeDbBacksourceLimiter;

    @Autowired
    private RedisCircuitBreaker redisCircuitBreaker;

    @Autowired
    @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN)
    private Executor l1RefreshExecutor;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private RedirectService springRedirectService;

    private RedirectService redirectService;

    @BeforeEach
    void setUp() {
        redirectService = new RedirectServiceImpl(
                shortLinkCoreService,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                meterRegistry,
                FIXED_CLOCK
        );
    }

    @Test
    void resolvesActiveShortLinkWithinValidityWindowIncludingBoundaries() {
        insertShortLink("ActWin01", "https://example.com/in-window", ShortLinkStatus.ACTIVE, null,
                FIXED_NOW.minusHours(1), FIXED_NOW.plusHours(1), "MARKETING", "101");

        RedirectTarget target = redirectService.resolve("ActWin01");
        assertThat(target.shortCode()).isEqualTo("ActWin01");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/in-window");
        assertThat(target.bizType()).isEqualTo("MARKETING");
        assertThat(target.bizId()).isEqualTo("101");

        insertShortLink("StartB01", "https://example.com/start-boundary", ShortLinkStatus.ACTIVE, null,
                FIXED_NOW, FIXED_NOW.plusDays(1), "MARKETING", "102");
        assertThat(redirectService.resolve("StartB01").targetUrl()).isEqualTo("https://example.com/start-boundary");

        insertShortLink("EndBnd01", "https://example.com/end-boundary", ShortLinkStatus.ACTIVE, null,
                FIXED_NOW.minusDays(1), FIXED_NOW, "MARKETING", "103");
        assertThat(redirectService.resolve("EndBnd01").targetUrl()).isEqualTo("https://example.com/end-boundary");
    }

    @Test
    void resolvesActiveShortLinkWhenNoValidityWindowLimitsSet() {
        insertShortLink("NoLim001", "https://example.com/no-limit", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "104");

        RedirectTarget target = springRedirectService.resolve("NoLim001");
        assertThat(target.shortCode()).isEqualTo("NoLim001");
        assertThat(target.targetUrl()).isEqualTo("https://example.com/no-limit");
        assertThat(target.bizType()).isEqualTo("MARKETING");
        assertThat(target.bizId()).isEqualTo("104");
    }

    @Test
    void resolvesShortCodeCaseSensitivelyAndThrowsWhenMissing() {
        insertShortLink("AbCd1234", "https://example.com/upper", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "105");
        insertShortLink("abcd1234", "https://example.com/lower", ShortLinkStatus.ACTIVE, null,
                null, null, "MARKETING", "105");

        assertThat(redirectService.resolve("AbCd1234").targetUrl()).isEqualTo("https://example.com/upper");
        assertThat(redirectService.resolve("abcd1234").targetUrl()).isEqualTo("https://example.com/lower");

        assertThatThrownBy(() -> redirectService.resolve("ABCD1234"))
                .isInstanceOf(ShortLinkNotFoundException.class);
        assertThatThrownBy(() -> redirectService.resolve("NoSuch01"))
                .isInstanceOf(ShortLinkNotFoundException.class);
    }

    @Test
    void throwsShortLinkNotFoundWhenMissingOrShortCodeDoesNotStrictlyMatch() {
        ShortLinkCoreService mockedCore = mock(ShortLinkCoreService.class);
        when(mockedCore.findByShortCode("Absent01")).thenReturn(Optional.empty());
        ShortLink mismatched = new ShortLink();
        mismatched.setShortCode("abcd1234");
        mismatched.setTargetUrl("https://example.com/lower");
        mismatched.setStatus(ShortLinkStatus.ACTIVE);
        mismatched.setBizType("MARKETING");
        mismatched.setBizId("10");
        when(mockedCore.findByShortCode("AbCd1234")).thenReturn(Optional.of(mismatched));

        RedirectService isolatedService = RedirectServiceTestSupport.builder()
                .shortLinkCoreService(mockedCore)
                .localRouteCache(localRouteCache)
                .routeBloomFilter(routeBloomFilter)
                .redisRouteCache(redisRouteCache)
                .routeSingleflight(routeSingleflight)
                .routeDbBacksourceLimiter(routeDbBacksourceLimiter)
                .redisCircuitBreaker(redisCircuitBreaker)
                .l1RefreshExecutor(l1RefreshExecutor)
                .meterRegistry(meterRegistry)
                .clock(FIXED_CLOCK)
                .build();

        assertThatThrownBy(() -> isolatedService.resolve("Absent01"))
                .isInstanceOf(ShortLinkNotFoundException.class)
                .hasMessageContaining("Absent01");
        assertThatThrownBy(() -> isolatedService.resolve("AbCd1234"))
                .isInstanceOf(ShortLinkNotFoundException.class)
                .hasMessageContaining("AbCd1234");
    }

    @ParameterizedTest
    @CsvSource({
            "DISABLED, TRACKING_LINK_NOT_ACTIVE, DRAFT",
            "DISABLED, TRACKING_LINK_PAUSED, PAUSED",
            "DISABLED, TRACKING_LINK_DISABLED, DISABLED",
            "DISABLED, CAMPAIGN_NOT_ACTIVE, DRAFT",
            "DISABLED, CAMPAIGN_PAUSED, PAUSED",
            "DISABLED, CAMPAIGN_ENDED, ENDED",
            "BLOCKED, CAMPAIGN_BLOCKED, BLOCKED",
            "DISABLED, CAMPAIGN_BANNED, BANNED"
    })
    void throwsRedirectUnavailableWithPreservedCodeWhenShortLinkIsNotActive(
            ShortLinkStatus status,
            String statusReason,
            String expectedMessageFragment
    ) {
        insertShortLink("Stat4101", "https://example.com/blocked", status, statusReason,
                null, null, "MARKETING", "106");

        assertThatThrownBy(() -> redirectService.resolve("Stat4101"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> {
                    RedirectUnavailableException unavailable = (RedirectUnavailableException) exception;
                    assertThat(unavailable.getCode()).isEqualTo(statusReason);
                    assertThat(unavailable.getMessage()).contains(expectedMessageFragment);
                });
    }

    @Test
    void usesDefaultCodesWhenStatusReasonIsNull() {
        insertShortLink("DefBlk01", "https://example.com/def-blocked", ShortLinkStatus.BLOCKED, null,
                null, null, "OTHER", "1");
        insertShortLink("DefDis01", "https://example.com/def-disabled", ShortLinkStatus.DISABLED, null,
                null, null, "OTHER", "1");

        assertThatThrownBy(() -> redirectService.resolve("DefBlk01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("CAMPAIGN_BLOCKED"));

        assertThatThrownBy(() -> redirectService.resolve("DefDis01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(ex -> assertThat(((RedirectUnavailableException) ex).getCode()).isEqualTo("TRACKING_LINK_DISABLED"));
    }

    @Test
    void throwsRedirectUnavailableWhenOutsideValidityWindow() {
        insertShortLink("Future01", "https://example.com/future", ShortLinkStatus.ACTIVE, null,
                FIXED_NOW.plusSeconds(1), FIXED_NOW.plusDays(1), "MARKETING", "107");

        assertThatThrownBy(() -> redirectService.resolve("Future01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> assertThat(((RedirectUnavailableException) exception).getCode())
                        .isEqualTo("CAMPAIGN_NOT_STARTED"));

        insertShortLink("Expire01", "https://example.com/expired", ShortLinkStatus.ACTIVE, null,
                FIXED_NOW.minusDays(1), FIXED_NOW.minusSeconds(1), "MARKETING", "108");

        assertThatThrownBy(() -> redirectService.resolve("Expire01"))
                .isInstanceOf(RedirectUnavailableException.class)
                .satisfies(exception -> assertThat(((RedirectUnavailableException) exception).getCode())
                        .isEqualTo("CAMPAIGN_EXPIRED"));
    }

    private void insertShortLink(
            String shortCode,
            String targetUrl,
            ShortLinkStatus status,
            String statusReason,
            LocalDateTime validFrom,
            LocalDateTime validUntil,
            String bizType,
            String bizId
    ) {
        ShortLink shortLink = new ShortLink();
        shortLink.setShortCode(shortCode);
        shortLink.setTargetUrl(targetUrl);
        shortLink.setStatus(status);
        shortLink.setStatusReason(statusReason);
        shortLink.setValidFrom(validFrom);
        shortLink.setValidUntil(validUntil);
        shortLink.setAppId("campaign-link");
        shortLink.setBizType(bizType);
        shortLink.setBizId(bizId);
        shortLink.setSyncVersion(0L);
        shortLinkMapper.insert(shortLink);
    }
}
