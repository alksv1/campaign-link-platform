package com.alksv1.campaignlink.redirect.controller;

import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.shortlink.event.ShortLinkClickEvent;
import com.alksv1.campaignlink.shortlink.service.ShortLinkClickEventPublisher;
import com.alksv1.campaignlink.shortlink.validation.TargetUrlNormalizer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

@Tag(name = "Redirect", description = "短链 302 跳转：校验短链状态及有效时间窗口，返回 302 Found 并发布点击事件")
@RestController
public class RedirectController {

    private static final Logger log = LoggerFactory.getLogger(RedirectController.class);

    private final RedirectService redirectService;
    private final ShortLinkClickEventPublisher clickEventPublisher;
    private final Clock clock;

    public RedirectController(
            RedirectService redirectService,
            ShortLinkClickEventPublisher clickEventPublisher,
            Clock clock
    ) {
        this.redirectService = Objects.requireNonNull(redirectService, "redirectService must not be null");
        this.clickEventPublisher = Objects.requireNonNull(clickEventPublisher, "clickEventPublisher must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Operation(
            summary = "短链 302 跳转",
            description = "区分大小写匹配短码，校验短链处于 ACTIVE 状态且在有效时间窗口内；校验通过后发布点击事件并返回 302 Found（附带 Location 与 Cache-Control: no-store 响应头）。浏览器端调试器会自动跟随 302 跳转并可能受目标站 CORS 限制，查看原始 302 与 Location / Cache-Control: no-store 头建议使用 `curl -i http://localhost:8080/r/{shortCode}`。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "302",
                    description = "校验通过，重定向至目标落地页",
                    headers = {
                            @Header(name = "Location", description = "目标落地页 URL", schema = @Schema(type = "string")),
                            @Header(name = "Cache-Control", description = "禁止缓存跳转结果（no-store）", schema = @Schema(type = "string"))
                    },
                    content = @Content
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "短码格式错误（须为 8 位 Base62）或短码不存在（code: TRACKING_LINK_NOT_FOUND），不会记录点击",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "410",
                    description = "短链不可用（非 ACTIVE、未到生效时间或已过期），不会记录点击",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "503",
                    description = "MySQL 路由回源并发限流触发快速降级（code: ROUTE_BACKSOURCE_OVERLOADED），附带 Retry-After 与 Cache-Control: no-store 响应头，不会记录点击",
                    headers = {
                            @Header(name = "Retry-After", description = "建议客户端稍后重试的秒数", schema = @Schema(type = "integer")),
                            @Header(name = "Cache-Control", description = "禁止缓存瞬时过载错误响应（no-store）", schema = @Schema(type = "string"))
                    },
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/r/{shortCode}")
    public ResponseEntity<Void> redirect(
            @PathVariable String shortCode,
            HttpServletRequest request
    ) {
        RedirectTarget target = redirectService.resolve(shortCode);
        URI location = resolveRedirectLocation(target);
        if (HttpMethod.GET.matches(request.getMethod())) {
            publishClickSafely(target, request);
        }
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(location)
                .cacheControl(CacheControl.noStore())
                .build();
    }

    private static URI resolveRedirectLocation(RedirectTarget target) {
        try {
            return TargetUrlNormalizer.toRedirectUri(target.targetUrl());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "Invalid redirect target URL for shortCode=" + target.shortCode(),
                    exception
            );
        }
    }

    private void publishClickSafely(RedirectTarget target, HttpServletRequest request) {
        try {
            clickEventPublisher.publish(new ShortLinkClickEvent(
                    target.shortCode(),
                    target.bizType(),
                    target.bizId(),
                    LocalDateTime.now(clock).truncatedTo(ChronoUnit.MILLIS),
                    extractClientIp(request),
                    request.getHeader(HttpHeaders.USER_AGENT),
                    request.getHeader(HttpHeaders.REFERER)
            ));
        } catch (Exception exception) {
            log.warn(
                    "发布短链点击事件失败，已忽略以保障 302 跳转正常返回: bizType={}, bizId={}, shortCode={}",
                    target.bizType(),
                    target.bizId(),
                    target.shortCode(),
                    exception
            );
        }
    }

    private static String extractClientIp(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        return (remoteAddr == null || remoteAddr.isBlank()) ? null : remoteAddr.trim();
    }
}
