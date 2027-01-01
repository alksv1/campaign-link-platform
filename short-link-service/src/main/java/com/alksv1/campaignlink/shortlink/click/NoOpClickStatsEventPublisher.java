package com.alksv1.campaignlink.shortlink.click;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(
        prefix = "short-link.click-events",
        name = "mode",
        havingValue = "disabled",
        matchIfMissing = true
)
public class NoOpClickStatsEventPublisher implements ClickStatsEventPublisher {

    @Override
    public void recordClick(ClickEventCommand command) {
        // Click event publishing is disabled.
    }
}
