package com.alksv1.campaignlink.redirect.controller;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.stats.dto.ClickEventRecordCommand;
import com.alksv1.campaignlink.stats.service.ClickEventRecorder;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "Redirect", description = "短链 302 跳转：校验短链与活动状态及时间窗口，返回 302 Found 并记录点击事件")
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

    @Operation(
            summary = "短链 302 跳转",
            description = "区分大小写匹配短码，校验短链与所属活动均为 ACTIVE 且处于活动有效时间窗口内；校验通过后记录点击事件并返回 302 Found（附带 Location 与 Cache-Control: no-store 响应头）。浏览器端调试器会自动跟随 302 跳转并可能受目标站 CORS 限制，查看原始 302 与 Location / Cache-Control: no-store 头建议使用 `curl -i http://localhost:8080/r/{shortCode}`。"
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
                    responseCode = "400",
                    description = "短码参数非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "短码或所属活动不存在（code: TRACKING_LINK_NOT_FOUND / CAMPAIGN_NOT_FOUND），不会记录点击",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "410",
                    description = "短链或活动不可用（非 ACTIVE、活动未开始或已过期），不会记录点击",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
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
