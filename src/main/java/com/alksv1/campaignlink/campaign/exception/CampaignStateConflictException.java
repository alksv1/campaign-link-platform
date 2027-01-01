package com.alksv1.campaignlink.campaign.exception;

/**
 * 活动状态冲突异常（映射为 {@code 409 Conflict}），用于防止常规编辑覆盖已封禁活动，或对未封禁活动重复解封。
 */
public class CampaignStateConflictException extends RuntimeException {

    public static final String CODE_CAMPAIGN_BLOCKED = "CAMPAIGN_BLOCKED";
    public static final String CODE_CAMPAIGN_NOT_BLOCKED = "CAMPAIGN_NOT_BLOCKED";

    private final String code;

    public CampaignStateConflictException(String code, String message) {
        super(message);
        this.code = code;
    }

    public static CampaignStateConflictException campaignBlocked(long campaignId) {
        return new CampaignStateConflictException(
                CODE_CAMPAIGN_BLOCKED,
                "活动 " + campaignId + " 已被风控封禁，无法通过常规更新接口修改，请先调用解封接口"
        );
    }

    public static CampaignStateConflictException campaignNotBlocked(long campaignId, String currentStatus) {
        return new CampaignStateConflictException(
                CODE_CAMPAIGN_NOT_BLOCKED,
                "活动 " + campaignId + " 当前未处于封禁状态（当前状态：" + currentStatus + "），无需解封"
        );
    }

    public String getCode() {
        return code;
    }
}
