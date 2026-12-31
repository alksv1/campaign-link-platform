package com.alksv1.campaignlink.redirect.exception;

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

    public static RedirectUnavailableException trackingLinkNotActive(String status) {
        if ("DRAFT".equals(status)) {
            return new RedirectUnavailableException("TRACKING_LINK_NOT_ACTIVE", "短链尚未启用，当前状态为 DRAFT");
        }
        if ("PAUSED".equals(status)) {
            return new RedirectUnavailableException("TRACKING_LINK_PAUSED", "短链已暂停访问，当前状态为 PAUSED");
        }
        if ("DISABLED".equals(status)) {
            return new RedirectUnavailableException("TRACKING_LINK_DISABLED", "短链已禁用，当前状态为 DISABLED");
        }
        return new RedirectUnavailableException("TRACKING_LINK_UNAVAILABLE", "短链不可用，当前状态为 " + status);
    }

    public static RedirectUnavailableException campaignNotActive(String status) {
        if ("DRAFT".equals(status)) {
            return new RedirectUnavailableException("CAMPAIGN_NOT_ACTIVE", "活动尚未启用，当前状态为 DRAFT");
        }
        if ("PAUSED".equals(status)) {
            return new RedirectUnavailableException("CAMPAIGN_PAUSED", "活动已暂停，当前状态为 PAUSED");
        }
        if ("ENDED".equals(status)) {
            return new RedirectUnavailableException("CAMPAIGN_ENDED", "活动已结束，当前状态为 ENDED");
        }
        if ("BLOCKED".equals(status)) {
            return new RedirectUnavailableException("CAMPAIGN_BLOCKED", "活动已被风控紧急封禁，当前状态为 BLOCKED");
        }
        if ("BANNED".equals(status)) {
            return new RedirectUnavailableException("CAMPAIGN_BANNED", "活动已被封禁，当前状态为 BANNED");
        }
        return new RedirectUnavailableException("CAMPAIGN_UNAVAILABLE", "活动不可用，当前状态为 " + status);
    }

    public static RedirectUnavailableException campaignNotStarted(LocalDateTime startAt) {
        return new RedirectUnavailableException("CAMPAIGN_NOT_STARTED", "活动尚未开始，开始时间为 " + startAt);
    }

    public static RedirectUnavailableException campaignExpired(LocalDateTime endAt) {
        return new RedirectUnavailableException("CAMPAIGN_EXPIRED", "活动已过有效期，结束时间为 " + endAt);
    }
}
