package com.alksv1.campaignlink.hotkey.dto;

import com.alksv1.campaignlink.hotkey.model.HotkeyState;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Instant;

@Schema(description = "单条实时热点短码观测项")
public record HotkeyItemResponse(
        @Schema(description = "短码标识", example = "AbCd1234") String shortCode,
        @Schema(description = "HeavyKeeper 实时估算访问次数", example = "512") long estimatedCount,
        @Schema(description = "滞回状态机当前状态（COLD / HOT_L1 / COOLING）", example = "HOT_L1") HotkeyState state,
        @Schema(description = "最近一次晋升至 HOT_L1 的 UTC 时间（冷态为 null）", nullable = true) Instant promotedAt,
        @Schema(description = "进入 COOLING 冷却观察态的 UTC 时间（非冷却态为 null）", nullable = true) Instant coolingStartedAt
) {
}
