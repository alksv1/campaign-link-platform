package com.alksv1.campaignlink.stats.model;

/**
 * 异步点击统计二态过载保护水位定义。
 *
 * <ul>
 *   <li>{@link #NORMAL}：正常全量统计（100% 精确 PV、完整渠道归因与低基数 User-Agent 解析）；</li>
 *   <li>{@link #SHEDDING}：过载弃数保护（在 {@code record} 入口立即短路丢弃，保护 302 跳转延迟与 JVM 内存安全）。</li>
 * </ul>
 */
public enum StatsDegradationLevel {

    NORMAL(0, "normal"),
    SHEDDING(1, "shedding");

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
