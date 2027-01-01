package com.alksv1.campaignlink.shortlink.click;

import com.alksv1.campaignlink.common.event.ClickStatsBatchMessage;

@FunctionalInterface
public interface ClickStatsBatchDispatcher {

    void dispatch(ClickStatsBatchMessage message);
}
