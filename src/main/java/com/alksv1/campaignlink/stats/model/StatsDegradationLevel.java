package com.alksv1.campaignlink.stats.model;

/**
 * 异步点击统计三级降级水位定义。
 *
 * <ul>
 *   <li>{@link #LEVEL_0}：正常全量统计（100% 精确 PV + 全量渠道归因 + 低基数 User-Agent 解析）；</li>
 *   <li>{@link #LEVEL_1}：轻量化降级（跳过 User-Agent 解析，保留 100% 精确 PV，按采样率保留真实渠道归因，其余归入 {@value #LEVEL_1_UNSAMPLED_CHANNEL}）；</li>
 *   <li>{@link #LEVEL_2}：统计熔断丢弃（在 {@code record} 入口立即短路，保护 302 跳转延迟与 JVM 内存安全）。</li>
 * </ul>
 */
public enum StatsDegradationLevel {

    LEVEL_0(0, "level_0"),
    LEVEL_1(1, "level_1"),
    LEVEL_2(2, "level_2");

    public static final String LEVEL_1_UNSAMPLED_CHANNEL = "UNSAMPLED";

    private final int code;
    private final String tagValue;

    StatsDegradationLevel(int code, String tagValue) {
        this.code = code;
        this.tagValue = tagValue;
    }

    public int code() {
        return code;
    }

    public String tagValue() {
        return tagValue;
    }
}
