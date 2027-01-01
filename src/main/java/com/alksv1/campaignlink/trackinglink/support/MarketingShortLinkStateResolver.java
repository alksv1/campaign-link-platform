package com.alksv1.campaignlink.trackinglink.support;

import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;

/**
 * 营销域活动/渠道短链状态到短链核心 {@link ShortLinkStatus} 与不可用原因码的映射解析器。
 * <p>
 * 保持与既有跳转优先级完全一致：活动 {@code BLOCKED} 最高优 -> 渠道短链非 {@code ACTIVE} -> 活动非 {@code ACTIVE} -> {@code ACTIVE}。
 */
public final class MarketingShortLinkStateResolver {

    public static final String MARKETING_BIZ_TYPE = "MARKETING";

    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_BLOCKED = "BLOCKED";

    private MarketingShortLinkStateResolver() {
    }

    public static ResolvedState resolve(String campaignStatus, String linkStatus) {
        if (STATUS_BLOCKED.equals(campaignStatus)) {
            return new ResolvedState(ShortLinkStatus.BLOCKED, "CAMPAIGN_BLOCKED");
        }
        String effectiveLinkStatus = linkStatus == null ? "DRAFT" : linkStatus;
        if (!STATUS_ACTIVE.equals(effectiveLinkStatus)) {
            return new ResolvedState(ShortLinkStatus.DISABLED, linkStatusReason(effectiveLinkStatus));
        }
        String effectiveCampaignStatus = campaignStatus == null ? "DRAFT" : campaignStatus;
        if (!STATUS_ACTIVE.equals(effectiveCampaignStatus)) {
            return new ResolvedState(ShortLinkStatus.DISABLED, campaignStatusReason(effectiveCampaignStatus));
        }
        return new ResolvedState(ShortLinkStatus.ACTIVE, null);
    }

    public static ResolvedState resolveForActiveLink(String campaignStatus) {
        return resolve(campaignStatus, STATUS_ACTIVE);
    }

    public static String linkStatusReason(String linkStatus) {
        if ("DRAFT".equals(linkStatus)) {
            return "TRACKING_LINK_NOT_ACTIVE";
        }
        if ("PAUSED".equals(linkStatus)) {
            return "TRACKING_LINK_PAUSED";
        }
        if ("DISABLED".equals(linkStatus)) {
            return "TRACKING_LINK_DISABLED";
        }
        return "TRACKING_LINK_UNAVAILABLE";
    }

    public static String campaignStatusReason(String campaignStatus) {
        if ("DRAFT".equals(campaignStatus)) {
            return "CAMPAIGN_NOT_ACTIVE";
        }
        if ("PAUSED".equals(campaignStatus)) {
            return "CAMPAIGN_PAUSED";
        }
        if ("ENDED".equals(campaignStatus)) {
            return "CAMPAIGN_ENDED";
        }
        if ("BLOCKED".equals(campaignStatus)) {
            return "CAMPAIGN_BLOCKED";
        }
        if ("BANNED".equals(campaignStatus)) {
            return "CAMPAIGN_BANNED";
        }
        return "CAMPAIGN_UNAVAILABLE";
    }

    public record ResolvedState(ShortLinkStatus status, String statusReason) {
    }
}
