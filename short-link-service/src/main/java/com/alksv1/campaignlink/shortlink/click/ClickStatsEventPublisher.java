package com.alksv1.campaignlink.shortlink.click;

public interface ClickStatsEventPublisher {

    void recordClick(ClickEventCommand command);
}
