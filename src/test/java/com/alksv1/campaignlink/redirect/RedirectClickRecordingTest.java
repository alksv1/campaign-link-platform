package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.config.GlobalExceptionHandler;
import com.alksv1.campaignlink.redirect.controller.RedirectController;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class RedirectClickRecordingTest {

    @Mock
    private RedirectService redirectService;

    @Mock
    private ClickEventRecorder clickEventRecorder;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new RedirectController(redirectService, clickEventRecorder))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void recordsClickEventWithRemoteAddrAndIgnoresSpoofedXForwardedFor() throws Exception {
        RedirectTarget target = new RedirectTarget(
                11L,
                22L,
                "AbCd1234",
                "douyin",
                "https://example.com/promo?channel=douyin"
        );
        when(redirectService.resolve("AbCd1234")).thenReturn(target);

        mvc.perform(get("/r/AbCd1234")
                        .header(HttpHeaders.REFERER, "https://www.douyin.com/video/1")
                        .header(HttpHeaders.USER_AGENT, "DouyinApp/29.0")
                        .header("X-Forwarded-For", "203.0.113.99")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.77");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/promo?channel=douyin"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        ArgumentCaptor<ClickEventRecordCommand> captor = ArgumentCaptor.forClass(ClickEventRecordCommand.class);
        verify(clickEventRecorder).record(captor.capture());

        ClickEventRecordCommand command = captor.getValue();
        assertThat(command.campaignId()).isEqualTo(11L);
        assertThat(command.trackingLinkId()).isEqualTo(22L);
        assertThat(command.shortCode()).isEqualTo("AbCd1234");
        assertThat(command.channel()).isEqualTo("douyin");
        assertThat(command.referer()).isEqualTo("https://www.douyin.com/video/1");
        assertThat(command.userAgent()).isEqualTo("DouyinApp/29.0");
        assertThat(command.clientIp()).isEqualTo("198.51.100.77");
        assertThat(command.clickedAt()).isNull();
    }

    @Test
    void recordsRemoteAddrEvenWhenMultiHopXForwardedForHeaderIsPresent() throws Exception {
        RedirectTarget target = new RedirectTarget(
                12L,
                23L,
                "FallBk01",
                "wechat",
                "https://example.com/wechat"
        );
        when(redirectService.resolve("FallBk01")).thenReturn(target);

        mvc.perform(get("/r/FallBk01")
                        .header("X-Forwarded-For", "203.0.113.99, 10.0.0.2")
                        .with(request -> {
                            request.setRemoteAddr(" 198.51.100.88 ");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/wechat"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        ArgumentCaptor<ClickEventRecordCommand> captor = ArgumentCaptor.forClass(ClickEventRecordCommand.class);
        verify(clickEventRecorder).record(captor.capture());
        assertThat(captor.getValue().clientIp()).isEqualTo("198.51.100.88");
    }

    @Test
    void recordsNullClientIpWhenRemoteAddrIsBlank() throws Exception {
        RedirectTarget target = new RedirectTarget(
                13L,
                24L,
                "BlankIp1",
                "wechat",
                "https://example.com/blank-ip"
        );
        when(redirectService.resolve("BlankIp1")).thenReturn(target);

        mvc.perform(get("/r/BlankIp1")
                        .header("X-Forwarded-For", "203.0.113.99")
                        .with(request -> {
                            request.setRemoteAddr("   ");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/blank-ip"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        ArgumentCaptor<ClickEventRecordCommand> captor = ArgumentCaptor.forClass(ClickEventRecordCommand.class);
        verify(clickEventRecorder).record(captor.capture());
        assertThat(captor.getValue().clientIp()).isNull();
    }

    @Test
    void stillReturns302FoundWhenClickEventRecorderThrowsException() throws Exception {
        RedirectTarget target = new RedirectTarget(
                15L,
                30L,
                "Safe302A",
                "wechat",
                "https://example.com/safe-redirect"
        );
        when(redirectService.resolve("Safe302A")).thenReturn(target);
        doThrow(new RuntimeException("Simulated recorder failure"))
                .when(clickEventRecorder).record(any(ClickEventRecordCommand.class));

        mvc.perform(get("/r/Safe302A")
                        .header(HttpHeaders.REFERER, "https://mp.weixin.qq.com/s/test")
                        .header(HttpHeaders.USER_AGENT, "MicroMessenger/8.0"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/safe-redirect"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        verify(clickEventRecorder).record(any(ClickEventRecordCommand.class));
    }

    @Test
    void doesNotRecordClickWhenRedirectIsRejectedWith404Or410() throws Exception {
        when(redirectService.resolve("Miss404A")).thenThrow(new TrackingLinkNotFoundException("Miss404A"));
        when(redirectService.resolve("Camp404A")).thenThrow(new CampaignNotFoundException(999L));
        when(redirectService.resolve("Gone410A")).thenThrow(RedirectUnavailableException.trackingLinkNotActive("PAUSED"));

        mvc.perform(get("/r/Miss404A"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_NOT_FOUND"));

        mvc.perform(get("/r/Camp404A"))
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("CAMPAIGN_NOT_FOUND"));

        mvc.perform(get("/r/Gone410A"))
                .andExpect(status().isGone())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("TRACKING_LINK_PAUSED"));

        verifyNoInteractions(clickEventRecorder);
    }

    @Test
    void encodesLegacyNonAsciiTargetUrlToAsciiBeforeRecordingClick() throws Exception {
        RedirectTarget target = new RedirectTarget(
                16L,
                31L,
                "CnLeg001",
                "wechat",
                "https://example.com/活动?tag=春招"
        );
        when(redirectService.resolve("CnLeg001")).thenReturn(target);

        mvc.perform(get("/r/CnLeg001"))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        verify(clickEventRecorder).record(any(ClickEventRecordCommand.class));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "https://example.com/invalid path",
            "ftp://example.com/file",
            "https:///missing-host",
            "https://example.com/bad\r\nX-Injected: 1"
    })
    void doesNotRecordClickWhenResolvedTargetUrlIsInvalid(String invalidTargetUrl) throws Exception {
        RedirectTarget target = new RedirectTarget(
                17L,
                32L,
                "BadUrl01",
                "wechat",
                invalidTargetUrl
        );
        when(redirectService.resolve("BadUrl01")).thenReturn(target);

        mvc.perform(get("/r/BadUrl01"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"));

        verifyNoInteractions(clickEventRecorder);
    }

    @Test
    void doesNotRecordClickForHeadRequestWhileStillReturning302WithHeaders() throws Exception {
        RedirectTarget target = new RedirectTarget(
                18L,
                33L,
                "Head302A",
                "wechat",
                "https://example.com/head-probe"
        );
        when(redirectService.resolve("Head302A")).thenReturn(target);

        mvc.perform(head("/r/Head302A")
                        .header(HttpHeaders.REFERER, "https://example.com/preview")
                        .header(HttpHeaders.USER_AGENT, "LinkPreviewBot/1.0")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.55");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/head-probe"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        verify(redirectService).resolve("Head302A");
        verifyNoInteractions(clickEventRecorder);

        mvc.perform(get("/r/Head302A")
                        .header(HttpHeaders.REFERER, "https://example.com/click")
                        .header(HttpHeaders.USER_AGENT, "Mozilla/5.0")
                        .with(request -> {
                            request.setRemoteAddr("198.51.100.56");
                            return request;
                        }))
                .andExpect(status().isFound())
                .andExpect(header().string(HttpHeaders.LOCATION, "https://example.com/head-probe"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        ArgumentCaptor<ClickEventRecordCommand> captor = ArgumentCaptor.forClass(ClickEventRecordCommand.class);
        verify(clickEventRecorder).record(captor.capture());
        assertThat(captor.getValue().shortCode()).isEqualTo("Head302A");
        assertThat(captor.getValue().clientIp()).isEqualTo("198.51.100.56");
    }

    @Test
    void returns503WithoutRecordingClickForBothGetAndHeadWhenBacksourceOverloaded() throws Exception {
        when(redirectService.resolve("Busy503A"))
                .thenThrow(new RouteBacksourceOverloadedException("Busy503A", 2));

        mvc.perform(get("/r/Busy503A")
                        .header(HttpHeaders.REFERER, "https://example.com/ref")
                        .header(HttpHeaders.USER_AGENT, "Mozilla/5.0"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.title").value("Service Unavailable"))
                .andExpect(jsonPath("$.code").value(RouteBacksourceOverloadedException.ERROR_CODE))
                .andExpect(jsonPath("$.detail").value(RouteBacksourceOverloadedException.DEFAULT_MESSAGE));

        mvc.perform(head("/r/Busy503A"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().doesNotExist(HttpHeaders.LOCATION));

        verifyNoInteractions(clickEventRecorder);
    }
}
