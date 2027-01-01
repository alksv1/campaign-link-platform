package com.alksv1.campaignlink.shortlink.event;

public record ShortLinkCreatedEvent(
        long shortLinkId,
        String shortCode
) {
}
