package com.alksv1.campaignlink.hotkey.model;

import java.time.Instant;
import java.util.Objects;

/**
 * 单个受追踪热点短码的不可变状态快照。
 *
 * @param shortCode        短码标识（非空白）
 * @param estimatedCount   最近一次对账时的估算访问次数（>= 0）
 * @param state            当前滞回状态
 * @param promotedAt       最近一次进入 {@link HotkeyState#HOT_L1} 的时间（冷态可为空）
 * @param coolingStartedAt 进入 {@link HotkeyState#COOLING} 的时间（非冷却态为空）
 * @param lastUpdatedAt    最近一次状态或计数刷新时间
 */
public record HotkeyStatus(
        String shortCode,
        long estimatedCount,
        HotkeyState state,
        Instant promotedAt,
        Instant coolingStartedAt,
        Instant lastUpdatedAt
) {

    public HotkeyStatus {
        if (shortCode == null || shortCode.isBlank()) {
            throw new IllegalArgumentException("shortCode must not be blank");
        }
        if (estimatedCount < 0L) {
            throw new IllegalArgumentException("estimatedCount must not be negative");
        }
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(lastUpdatedAt, "lastUpdatedAt must not be null");
    }
}
