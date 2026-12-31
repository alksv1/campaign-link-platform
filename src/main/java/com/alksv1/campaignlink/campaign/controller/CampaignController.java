package com.alksv1.campaignlink.campaign.controller;

import com.alksv1.campaignlink.campaign.dto.CampaignBlockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignCreateRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.dto.CampaignUnblockRequest;
import com.alksv1.campaignlink.campaign.dto.CampaignUpdateRequest;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.common.dto.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@Tag(name = "Campaigns", description = "营销活动管理：创建、查询与更新活动及其状态与有效时间窗口")
@RestController
@RequestMapping("/api/campaigns")
public class CampaignController {

    private final CampaignService service;

    public CampaignController(CampaignService service) {
        this.service = service;
    }

    @Operation(
            summary = "创建营销活动",
            description = "创建新的营销活动；status 可选且默认 DRAFT，支持设置起止时间窗口（endAt 须晚于 startAt）。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "201",
                    description = "创建成功",
                    headers = @Header(name = "Location", description = "新建活动资源路径", schema = @Schema(type = "string")),
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "请求参数校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PostMapping
    public ResponseEntity<CampaignResponse> create(@Valid @RequestBody CampaignCreateRequest request) {
        CampaignResponse created = service.create(request);
        return ResponseEntity.created(URI.create("/api/campaigns/" + created.id())).body(created);
    }

    @Operation(summary = "按 ID 查询活动详情", description = "根据活动 ID 查询单个营销活动详情。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "活动 ID 非法（须为正整数）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping("/{id}")
    public CampaignResponse getById(@PathVariable @Positive long id) {
        return service.getById(id);
    }

    @Operation(
            summary = "分页查询活动列表",
            description = "分页查询营销活动列表，按 ID 降序排列；支持按活动状态精确过滤，每页最多返回 100 条。"
    )
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "查询成功"),
            @ApiResponse(
                    responseCode = "400",
                    description = "分页或状态过滤参数校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping
    public PageResponse<CampaignResponse> list(
            @Parameter(description = "页码（从 1 开始）", example = "1")
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @Parameter(description = "每页条数（范围 1-100）", example = "20")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @Parameter(
                    description = "按活动状态精确过滤（可选）",
                    schema = @Schema(allowableValues = {"DRAFT", "ACTIVE", "PAUSED", "ENDED", "BLOCKED", "BANNED"})
            )
            @RequestParam(required = false) @Pattern(regexp = "DRAFT|ACTIVE|PAUSED|ENDED|BLOCKED|BANNED") String status
    ) {
        return service.list(page, size, status);
    }

    @Operation(summary = "更新营销活动", description = "更新活动名称、状态及有效时间窗口；已被风控封禁的活动禁止通过本接口修改。")
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "更新成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "路径参数或请求体校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "409",
                    description = "活动处于风控封禁状态，禁止通过常规编辑接口修改（code: CAMPAIGN_BLOCKED）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PutMapping("/{id}")
    public CampaignResponse update(@PathVariable @Positive long id, @Valid @RequestBody CampaignUpdateRequest request) {
        return service.update(id, request);
    }

    @Operation(
            summary = "风控紧急封禁营销活动",
            description = "原子递增 banVersion 并置状态为 BLOCKED，事务提交后立即写入双层封禁闸门、强制清理 L2/L1 路由缓存并将热点短码移出 HOT_L1 延长缓存态。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "封禁成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "路径参数或封禁原因校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PostMapping("/{id}/block")
    public CampaignResponse block(@PathVariable @Positive long id, @Valid @RequestBody CampaignBlockRequest request) {
        return service.block(id, request);
    }

    @Operation(
            summary = "解除活动风控封禁",
            description = "原子递增 banVersion、清空封禁原因与封禁时间并恢复为目标状态（默认 PAUSED，可选 ACTIVE），事务提交后同步解封双层闸门并失效相关路由缓存。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "解封成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = CampaignResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "路径参数或目标状态校验失败",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "404",
                    description = "活动不存在（code: CAMPAIGN_NOT_FOUND）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            ),
            @ApiResponse(
                    responseCode = "409",
                    description = "活动当前未处于 BLOCKED 状态（code: CAMPAIGN_NOT_BLOCKED）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @PostMapping("/{id}/unblock")
    public CampaignResponse unblock(
            @PathVariable @Positive long id,
            @Valid @RequestBody(required = false) CampaignUnblockRequest request
    ) {
        return service.unblock(id, request);
    }
}
