package com.alksv1.campaignlink.hotkey.controller;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.dto.HotkeyItemResponse;
import com.alksv1.campaignlink.hotkey.dto.HotkeysResponse;
import com.alksv1.campaignlink.hotkey.model.HotkeyEntry;
import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import com.alksv1.campaignlink.hotkey.model.HotkeyStatus;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Tag(name = "Hotkeys", description = "实时热点观测：查询 HeavyKeeper Top-K 热点短码、估算访问频次与 L1 自动晋升滞回状态")
@RestController
@RequestMapping("/api/hotkeys")
public class HotkeyController {

    private final HotkeyProperties properties;
    private final HotkeyDetector hotkeyDetector;
    private final HotkeyPromotionManager hotkeyPromotionManager;

    public HotkeyController(
            HotkeyProperties properties,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager
    ) {
        this.properties = properties;
        this.hotkeyDetector = hotkeyDetector;
        this.hotkeyPromotionManager = hotkeyPromotionManager;
    }

    @Operation(
            summary = "查询实时热点短码与晋升状态",
            description = "无锁读取 HeavyKeeper 当前 Top-K 热点快照，并结合滞回状态机返回各短码的晋升状态（COLD / HOT_L1 / COOLING）及时间戳。"
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "查询成功",
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = HotkeysResponse.class))
            ),
            @ApiResponse(
                    responseCode = "400",
                    description = "limit 参数非法（允许范围 1-100）",
                    content = @Content(mediaType = MediaType.APPLICATION_PROBLEM_JSON_VALUE, schema = @Schema(implementation = ProblemDetail.class))
            )
    })
    @GetMapping
    public HotkeysResponse getHotkeys(
            @Parameter(description = "最多返回的热点短码条数（默认 20，范围 1-100）")
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit
    ) {
        List<HotkeyEntry> topEntries = hotkeyDetector.topK(limit);
        List<HotkeyItemResponse> items = new ArrayList<>(Math.min(limit, topEntries.size() + 4));
        Set<String> seen = HashSet.newHashSet(topEntries.size());

        for (HotkeyEntry entry : topEntries) {
            Optional<HotkeyStatus> statusOpt = hotkeyPromotionManager.statusOf(entry.key());
            HotkeyState state = statusOpt.map(HotkeyStatus::state).orElse(HotkeyState.COLD);
            items.add(new HotkeyItemResponse(
                    entry.key(),
                    entry.estimatedCount(),
                    state,
                    statusOpt.map(HotkeyStatus::promotedAt).orElse(null),
                    statusOpt.map(HotkeyStatus::coolingStartedAt).orElse(null)
            ));
            seen.add(entry.key());
        }

        if (items.size() < limit) {
            for (HotkeyStatus status : hotkeyPromotionManager.activeAndCoolingStatuses()) {
                if (items.size() >= limit) {
                    break;
                }
                if (seen.add(status.shortCode())) {
                    items.add(new HotkeyItemResponse(
                            status.shortCode(),
                            status.estimatedCount(),
                            status.state(),
                            status.promotedAt(),
                            status.coolingStartedAt()
                    ));
                }
            }
        }

        return new HotkeysResponse(
                properties.enabled(),
                properties.promotionEnabled(),
                properties.promoteThreshold(),
                properties.demoteThreshold(),
                properties.hotL1LogicalTtlSeconds(),
                hotkeyPromotionManager.activeHotCount(),
                hotkeyPromotionManager.coolingCount(),
                List.copyOf(items)
        );
    }
}
