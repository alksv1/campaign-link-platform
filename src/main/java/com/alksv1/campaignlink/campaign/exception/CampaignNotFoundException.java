package com.alksv1.campaignlink.campaign.exception;

public class CampaignNotFoundException extends RuntimeException {

    public CampaignNotFoundException(long id) {
        super("活动不存在，ID 为 " + id);
    }
}
