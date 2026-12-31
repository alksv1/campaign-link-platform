package com.alksv1.campaignlink.hotkey.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "实时热点探测与 L1 自动晋升观测响应")
public record HotkeysResponse(
        @Schema(description = "热点探测模块总开关是否开启", example = "true") boolean enabled,
        @Schema(description = "L1 热点自动晋升开关是否开启", example = "true") boolean promotionEnabled,
        @Schema(description = "晋升阈值 T_up（达到或超过该估算计数时从 COLD/COOLING 进入 HOT_L1）", example = "200") long promoteThreshold,
        @Schema(description = "降级阈值 T_down（低于或等于该估算计数且满最小保持时长后进入 COOLING）", example = "100") long demoteThreshold,
        @Schema(description = "HOT_L1 热点短码在 L1 Caffeine 中的延长逻辑过期时间（秒）", example = "120") long hotL1LogicalTtlSeconds,
        @Schema(description = "当前处于 HOT_L1 状态的短码数量", example = "3") int activeHotCount,
        @Schema(description = "当前处于 COOLING 冷却观察态的短码数量", example = "1") int coolingCount,
        @Schema(description = "按估算访问频次降序排列的实时热点短码列表") List<HotkeyItemResponse> hotkeys
) {
}
