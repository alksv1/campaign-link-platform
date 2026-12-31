package com.alksv1.campaignlink.hotkey.model;

/**
 * 热点短码滞回状态机（Hysteresis State Machine）状态枚举。
 *
 * <p>状态流转：{@code COLD -> HOT_L1 -> COOLING -> COLD}（冷却期内流量反弹时可立即
 * {@code COOLING -> HOT_L1}），用于消除临界阈值附近的抖动（flapping）。</p>
 */
public enum HotkeyState {

    COLD("cold"),
    HOT_L1("hot_l1"),
    COOLING("cooling");

    private final String tagValue;

    HotkeyState(String tagValue) {
        this.tagValue = tagValue;
    }

    public String tagValue() {
        return tagValue;
    }
}
