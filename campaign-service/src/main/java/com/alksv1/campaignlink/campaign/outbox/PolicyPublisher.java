package com.alksv1.campaignlink.campaign.outbox;

import com.alksv1.campaignlink.common.event.BizPolicySyncMessage;

@FunctionalInterface
public interface PolicyPublisher {
    void publish(BizPolicySyncMessage message) throws Exception;
}
