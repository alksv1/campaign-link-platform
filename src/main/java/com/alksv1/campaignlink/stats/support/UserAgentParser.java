package com.alksv1.campaignlink.stats.support;

import java.util.Locale;

/**
 * 零依赖、低基数 User-Agent 轻量解析器（纯字符串匹配，无正则回溯开销）。
 *
 * <p>专门在异步聚合后台线程执行（不占用 HTTP 302 跳转线程），将原始 {@code User-Agent} 归类为
 * 有界低基数维度 {@code deviceType} 与 {@code browserType}，避免高基数维度膨胀分钟聚合表。</p>
 */
public final class UserAgentParser {

    public static final String DEVICE_BOT = "BOT";
    public static final String DEVICE_TABLET = "TABLET";
    public static final String DEVICE_MOBILE = "MOBILE";
    public static final String DEVICE_DESKTOP = "DESKTOP";
    public static final String DEVICE_UNKNOWN = "UNKNOWN";

    public static final String BROWSER_WECHAT = "WECHAT";
    public static final String BROWSER_EDGE = "EDGE";
    public static final String BROWSER_CHROME = "CHROME";
    public static final String BROWSER_FIREFOX = "FIREFOX";
    public static final String BROWSER_SAFARI = "SAFARI";
    public static final String BROWSER_CURL = "CURL";
    public static final String BROWSER_WRK = "WRK";
    public static final String BROWSER_OTHER = "OTHER";
    public static final String BROWSER_UNKNOWN = "UNKNOWN";

    public static final ParsedUserAgent UNKNOWN = new ParsedUserAgent(DEVICE_UNKNOWN, BROWSER_UNKNOWN);

    /**
     * 限制单次解析扫描的最大字符数，防止超长恶意请求头放大后台 CPU 与内存分配。
     */
    private static final int MAX_PARSE_LENGTH = 512;

    private UserAgentParser() {
    }

    /**
     * 解析原始 User-Agent 为低基数设备与浏览器维度；空值或空白输入返回 {@link #UNKNOWN}，永不抛异常。
     */
    public static ParsedUserAgent parse(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return UNKNOWN;
        }
        String trimmed = userAgent.trim();
        String bounded = trimmed.length() > MAX_PARSE_LENGTH
                ? trimmed.substring(0, MAX_PARSE_LENGTH)
                : trimmed;
        String lower = bounded.toLowerCase(Locale.ROOT);
        return new ParsedUserAgent(detectDeviceType(lower), detectBrowserType(lower));
    }

    private static String detectDeviceType(String lower) {
        if (isBotOrCliClient(lower)) {
            return DEVICE_BOT;
        }
        // iPad 与 Android 平板常携带 Mobile 或 Linux 字样，必须先于 MOBILE / DESKTOP 判断
        if (lower.contains("ipad")
                || lower.contains("tablet")
                || lower.contains("playbook")
                || lower.contains("silk/")
                || (lower.contains("android") && !lower.contains("mobile"))) {
            return DEVICE_TABLET;
        }
        if (lower.contains("iphone")
                || lower.contains("ipod")
                || lower.contains("mobile")
                || lower.contains("android")
                || lower.contains("windows phone")
                || lower.contains("blackberry")
                || lower.contains("harmonyos")) {
            return DEVICE_MOBILE;
        }
        if (lower.contains("windows nt")
                || lower.contains("win64")
                || lower.contains("wow64")
                || lower.contains("macintosh")
                || lower.contains("mac os x")
                || lower.contains("x11")
                || lower.contains("cros")
                || lower.contains("linux")) {
            return DEVICE_DESKTOP;
        }
        return DEVICE_UNKNOWN;
    }

    private static String detectBrowserType(String lower) {
        // 微信内置浏览器、Edge、Chrome 均会在 UA 中附带 Safari/Chrome 字样，按特异性从高到低匹配
        if (lower.contains("micromessenger")) {
            return BROWSER_WECHAT;
        }
        if (isWrkClient(lower)) {
            return BROWSER_WRK;
        }
        if (isCurlClient(lower)) {
            return BROWSER_CURL;
        }
        if (lower.contains("edg/")
                || lower.contains("edga/")
                || lower.contains("edgios/")
                || lower.contains("edge/")) {
            return BROWSER_EDGE;
        }
        if (lower.contains("firefox/") || lower.contains("fxios/")) {
            return BROWSER_FIREFOX;
        }
        if (lower.contains("chrome/") || lower.contains("crios/") || lower.contains("chromium/")) {
            return BROWSER_CHROME;
        }
        if (lower.contains("safari/")) {
            return BROWSER_SAFARI;
        }
        return BROWSER_OTHER;
    }

    private static boolean isBotOrCliClient(String lower) {
        return lower.contains("bot")
                || lower.contains("spider")
                || lower.contains("crawl")
                || lower.contains("slurp")
                || lower.contains("headless")
                || lower.contains("uptime")
                || lower.contains("probe")
                || isCurlClient(lower)
                || isWrkClient(lower)
                || lower.contains("wget/")
                || lower.contains("python-requests")
                || lower.contains("go-http-client")
                || lower.contains("apache-httpclient")
                || lower.contains("java/");
    }

    private static boolean isCurlClient(String lower) {
        return lower.contains("curl/") || lower.equals("curl") || lower.startsWith("curl ");
    }

    private static boolean isWrkClient(String lower) {
        return lower.contains("wrk/") || lower.equals("wrk") || lower.startsWith("wrk ");
    }

    public record ParsedUserAgent(String deviceType, String browserType) {
    }
}
