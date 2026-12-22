package com.alksv1.campaignlink.redirect.controller;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RedirectController {

    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);
    private static final String HEADER_X_FORWARDED_FOR = "X-Forwarded-For";

    private final RedirectService redirectService;
    private final ClickEventRecorder clickEventRecorder;

    public RedirectController(RedirectService redirectService, ClickEventRecorder clickEventRecorder) {
        this.redirectService = redirectService;
        this.clickEventRecorder = clickEventRecorder;
    }

    @GetMapping("/r/{shortCode}")
    public ResponseEntity<Void> redirect(
            @PathVariable @NotBlank @Size(max = 64) String shortCode,
            HttpServletRequest request
    ) {
        RedirectTarget target = redirectService.resolve(shortCode);
        recordClickSafely(target, request);
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, target.targetUrl())
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private void recordClickSafely(RedirectTarget target, HttpServletRequest request) {
        try {
            clickEventRecorder.record(new ClickEventRecordCommand(
                    target.campaignId(),
                    target.trackingLinkId(),
                    target.shortCode(),
                    target.channel(),
                    request.getHeader(HttpHeaders.REFERER),
                    request.getHeader(HttpHeaders.USER_AGENT),
                    extractClientIp(request)
            ));
        } catch (Exception exception) {
            log.warn(
                    "记录短链点击事件失败，已忽略以保障 302 跳转正常返回: campaignId={}, trackingLinkId={}, shortCode={}",
                    target.campaignId(),
                    target.trackingLinkId(),
                    target.shortCode(),
                    exception
            );
        }
    }

    private static String extractClientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader(HEADER_X_FORWARDED_FOR);
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int commaIndex = forwardedFor.indexOf(',');
            String firstSegment = commaIndex >= 0 ? forwardedFor.substring(0, commaIndex) : forwardedFor;
            String trimmed = firstSegment.trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? null : remoteAddr.trim();
    }

    @ExceptionHandler(TrackingLinkNotFoundException.class)
    public ProblemDetail handleTrackingLinkNotFound(TrackingLinkNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "TRACKING_LINK_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(CampaignNotFoundException.class)
    public ProblemDetail handleCampaignNotFound(CampaignNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "CAMPAIGN_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(RedirectUnavailableException.class)
    public ProblemDetail handleRedirectUnavailable(RedirectUnavailableException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.GONE, exception.getMessage());
        problem.setProperty("code", exception.getCode());
        return problem;
    }
}
