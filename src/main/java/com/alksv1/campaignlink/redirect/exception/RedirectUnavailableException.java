package com.alksv1.campaignlink.redirect.exception;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

import java.time.LocalDateTime;

public class RedirectUnavailableException extends RuntimeException {

    private final String code;

    public RedirectUnavailableException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }

    public static RedirectUnavailableException forStatus(ShortLinkStatus status, String statusReason) {
        String code;
        if (statusReason != null && !statusReason.isBlank()) {
            code = statusReason.trim();
        } else if (status == ShortLinkStatus.BLOCKED) {
            code = "CAMPAIGN_BLOCKED";
        } else {
            code = "TRACKING_LINK_DISABLED";
        }
        return new RedirectUnavailableException(code, resolveMessage(code, status));
    }

    public static RedirectUnavailableException notYetValid(LocalDateTime validFrom) {
        return new RedirectUnavailableException("CAMPAIGN_NOT_STARTED", "活动尚未开始，开始时间为 " + validFrom);
    }

    public static RedirectUnavailableException expired(LocalDateTime validUntil) {
        return new RedirectUnavailableException("CAMPAIGN_EXPIRED", "活动已过有效期，结束时间为 " + validUntil);
    }

    private static String resolveMessage(String code, ShortLinkStatus status) {
        return switch (code) {
            case "TRACKING_LINK_NOT_ACTIVE" -> "短链尚未启用，当前状态为 DRAFT";
            case "TRACKING_LINK_PAUSED" -> "短链已暂停访问，当前状态为 PAUSED";
            case "TRACKING_LINK_DISABLED" -> "短链已禁用，当前状态为 DISABLED";
            case "CAMPAIGN_NOT_ACTIVE" -> "活动尚未启用，当前状态为 DRAFT";
            case "CAMPAIGN_PAUSED" -> "活动已暂停，当前状态为 PAUSED";
            case "CAMPAIGN_ENDED" -> "活动已结束，当前状态为 ENDED";
            case "CAMPAIGN_BLOCKED" -> "活动已被风控紧急封禁，当前状态为 BLOCKED";
            case "CAMPAIGN_BANNED" -> "活动已被封禁，当前状态为 BANNED";
            default -> "短链不可用，当前状态为 " + status;
        };
    }
}
