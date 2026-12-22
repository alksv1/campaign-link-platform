package com.alksv1.campaignlink.trackinglink.controller;

import com.alksv1.campaignlink.campaign.exception.CampaignNotFoundException;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkCreateRequest;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkStatusUpdateRequest;
import com.alksv1.campaignlink.trackinglink.exception.ShortCodeGenerationException;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@Tag(name = "Tracking Links", description = "渠道短链管理：为活动生成 8 位区分大小写短码、查询短链及切换短链状态")
@RestController
@RequestMapping("/api")
public class TrackingLinkController {

    private final TrackingLinkService service;

    public TrackingLinkController(TrackingLinkService service) {
        this.service = service;
    }

    @Operation(
            summary = "创建渠道短链",
            description = "为指定活动创建渠道短链，校验 http/https 目标地址并生成 8 位区分大小写的全局唯一短码；status 可选且默认 DRAFT。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "201",
                    description = "创建成功",
                    headers = @Header(name = "Location", description = "新建短链资源路径", schema = @Schema(type = "string")),
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TrackingLinkResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "请求参数校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "所属活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "503",
                    description = "短码生成重试耗尽（code: SHORT_CODE_GENERATION_FAILED）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PostMapping("/campaigns/{campaignId}/tracking-links")
    public ResponseEntity<TrackingLinkResponse> create(
            @PathVariable @Positive long campaignId,
            @Valid @RequestBody TrackingLinkCreateRequest request
    ) {
        TrackingLinkResponse created = service.create(campaignId, request);
        return ResponseEntity.created(URI.create("/api/tracking-links/" + created.id())).body(created);
    }

    @Operation(summary = "按活动查询短链列表", description = "查询指定活动下的全部渠道短链。")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "查询成功"),
            @ApiResponse(
                    responseCode = "400",
                    description = "活动 ID 非法（须为正整数）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "所属活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/campaigns/{campaignId}/tracking-links")
    public List<TrackingLinkResponse> listByCampaignId(@PathVariable @Positive long campaignId) {
        return service.listByCampaignId(campaignId);
    }

    @Operation(summary = "按 ID 查询短链详情", description = "根据短链主键 ID 查询渠道短链详情。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TrackingLinkResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "短链 ID 非法（须为正整数）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "短链不存在（code: TRACKING_LINK_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/tracking-links/{id}")
    public TrackingLinkResponse getById(@PathVariable @Positive long id) {
        return service.getById(id);
    }

    @Operation(summary = "按短码查询短链详情", description = "根据 8 位短码精确查询短链详情（区分大小写）。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TrackingLinkResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "短码参数非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "短链不存在（code: TRACKING_LINK_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/tracking-links/code/{shortCode}")
    public TrackingLinkResponse getByShortCode(@PathVariable @NotBlank @Size(max = 64) String shortCode) {
        return service.getByShortCode(shortCode);
    }

    @Operation(summary = "更新短链状态", description = "切换渠道短链状态（DRAFT / ACTIVE / PAUSED / DISABLED）。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "状态更新成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = TrackingLinkResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "短链 ID 或状态值非法",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "短链不存在（code: TRACKING_LINK_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PatchMapping("/tracking-links/{id}/status")
    public TrackingLinkResponse updateStatus(
            @PathVariable @Positive long id,
            @Valid @RequestBody TrackingLinkStatusUpdateRequest request
    ) {
        return service.updateStatus(id, request);
    }

    @ExceptionHandler(CampaignNotFoundException.class)
    public ProblemDetail handleCampaignNotFound(CampaignNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "CAMPAIGN_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(TrackingLinkNotFoundException.class)
    public ProblemDetail handleTrackingLinkNotFound(TrackingLinkNotFoundException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, exception.getMessage());
        problem.setProperty("code", "TRACKING_LINK_NOT_FOUND");
        return problem;
    }

    @ExceptionHandler(ShortCodeGenerationException.class)
    public ProblemDetail handleShortCodeGenerationFailed(ShortCodeGenerationException exception) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, exception.getMessage());
        problem.setProperty("code", "SHORT_CODE_GENERATION_FAILED");
        return problem;
    }
}
