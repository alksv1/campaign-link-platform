package com.alksv1.campaignlink.hotkey.model;

/**
 * 热点探测 Top-K 不可变条目快照。
 *
 * @param key            短码标识（非空白）
 * @param estimatedCount HeavyKeeper 估算访问次数（严格大于 0）
 */
public record HotkeyEntry(String key, long estimatedCount) {

    public HotkeyEntry {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (estimatedCount <= 0L) {
            throw new IllegalArgumentException("estimatedCount must be positive");
        }
    }
}
