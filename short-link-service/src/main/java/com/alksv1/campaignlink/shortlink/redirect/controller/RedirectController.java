package com.alksv1.campaignlink.shortlink.redirect.controller;

import com.alksv1.campaignlink.common.util.TargetUrlValidator;
import com.alksv1.campaignlink.shortlink.click.ClickEventCommand;
import com.alksv1.campaignlink.shortlink.click.ClickStatsEventPublisher;
import com.alksv1.campaignlink.shortlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.shortlink.redirect.service.RedirectService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@Tag(name = "Redirect", description = "Public HTTP 302 short link redirect endpoint")
@RestController
public class RedirectController {

    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);

    private final RedirectService redirectService;
    private final ClickStatsEventPublisher clickStatsEventPublisher;

    public RedirectController(
            RedirectService redirectService,
            ClickStatsEventPublisher clickStatsEventPublisher
    ) {
        this.redirectService = redirectService;
        this.clickStatsEventPublisher = clickStatsEventPublisher;
    }

    @Operation(
            summary = "Redirect short link via HTTP 302",
            description = "Resolves an 8-character Base62 short code, validates policy/link status and validity window, records clicks on GET only, and returns HTTP 302 Found with Cache-Control: no-store."
    )
    @GetMapping("/r/{shortCode}")
    public ResponseEntity<Void> redirect(
            @PathVariable String shortCode,
            HttpServletRequest request
    ) {
        RedirectTarget target = redirectService.resolve(shortCode);
        URI location = resolveRedirectLocation(target);
        if (HttpMethod.GET.matches(request.getMethod())) {
            recordClickSafely(target, request);
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(location)
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private static URI resolveRedirectLocation(RedirectTarget target) {
        try {
            return TargetUrlValidator.toRedirectUri(target.targetUrl());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "Invalid redirect target URL for shortCode=" + target.shortCode(),
                    exception
            );
        }
    }

    private void recordClickSafely(RedirectTarget target, HttpServletRequest request) {
        try {
            clickStatsEventPublisher.recordClick(new ClickEventCommand(
                    target.appId(),
                    target.bizType(),
                    target.bizId(),
                    target.shortCode(),
                    request.getHeader(HttpHeaders.USER_AGENT)
            ));
        } catch (Exception exception) {
            log.warn(
                    "Failed to record click event; ignored to preserve 302 redirect: appId={}, bizType={}, bizId={}, shortCode={}",
                    target.appId(),
                    target.bizType(),
                    target.bizId(),
                    target.shortCode(),
                    exception
            );
        }
    }
}
