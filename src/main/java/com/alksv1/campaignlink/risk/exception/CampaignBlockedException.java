package com.alksv1.campaignlink.risk.exception;

import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;

/**
 * 活动处于风控封禁态时抛出的跳转拦截异常，统一映射为 {@code 410 Gone}（{@code code: CAMPAIGN_BLOCKED}，
 * 附带 {@code Cache-Control: no-store}）。
 */
public class CampaignBlockedException extends RedirectUnavailableException {

    public static final String ERROR_CODE = "CAMPAIGN_BLOCKED";

    private final long campaignId;
    private final long banVersion;
    private final String reason;

    public CampaignBlockedException(long campaignId, long banVersion, String reason, String message) {
        super(ERROR_CODE, message);
        this.campaignId = campaignId;
        this.banVersion = banVersion;
        this.reason = reason;
    }

    public static CampaignBlockedException forCampaign(long campaignId, long banVersion, String reason) {
        String detail = (reason != null && !reason.isBlank())
                ? "活动已被风控紧急封禁，当前状态为 BLOCKED（原因：" + reason + "）"
                : "活动已被风控紧急封禁，当前状态为 BLOCKED";
        return new CampaignBlockedException(campaignId, banVersion, reason, detail);
    }

    public long getCampaignId() {
        return campaignId;
    }

    public long getBanVersion() {
        return banVersion;
    }

    public String getReason() {
        return reason;
    }
}
