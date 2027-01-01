package com.alksv1.campaignlink.stats.model;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * 分钟级点击预聚合桶模型。
 *
 * <p>在构造时完成字段校验与维度归一化：时间桶统一截断至整分钟，
 * 空设备/浏览器维度统一归一化为 {@code UNKNOWN}，确保与唯一键约束完全对齐。</p>
 */
public record ClickStatsBucket(
        Long campaignId,
        Long trackingLinkId,
        String channel,
        LocalDateTime statMinute,
        String deviceType,
        String browserType,
        long clickCount
) {

    public static final String UNKNOWN_DIMENSION = "UNKNOWN";
    public static final int MAX_CHANNEL_LENGTH = 64;
    public static final int MAX_DEVICE_TYPE_LENGTH = 32;
    public static final int MAX_BROWSER_TYPE_LENGTH = 32;

    public ClickStatsBucket {
        if (campaignId == null || campaignId <= 0) {
            throw new IllegalArgumentException("campaignId must be positive");
        }
        if (trackingLinkId == null || trackingLinkId <= 0) {
            throw new IllegalArgumentException("trackingLinkId must be positive");
        }
        if (channel == null) {
            throw new IllegalArgumentException("channel must not be blank");
        }
        channel = channel.trim();
        if (channel.isBlank()) {
            throw new IllegalArgumentException("channel must not be blank");
        }
        if (channel.length() > MAX_CHANNEL_LENGTH) {
            throw new IllegalArgumentException("channel length must not exceed " + MAX_CHANNEL_LENGTH);
        }
        if (statMinute == null) {
            throw new IllegalArgumentException("statMinute must not be null");
        }
        statMinute = statMinute.truncatedTo(ChronoUnit.MINUTES);
        deviceType = normalizeDimension(deviceType, MAX_DEVICE_TYPE_LENGTH);
        browserType = normalizeDimension(browserType, MAX_BROWSER_TYPE_LENGTH);
        if (clickCount <= 0) {
            throw new IllegalArgumentException("clickCount must be positive");
        }
    }

    private static String normalizeDimension(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return UNKNOWN_DIMENSION;
        }
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        int endIndex = maxLength;
        if (Character.isHighSurrogate(normalized.charAt(endIndex - 1))) {
            endIndex--;
        }
        return normalized.substring(0, endIndex);
    }
}
