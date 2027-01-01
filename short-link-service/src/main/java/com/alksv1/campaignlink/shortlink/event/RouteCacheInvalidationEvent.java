package com.alksv1.campaignlink.shortlink.event;

import java.util.List;

public record RouteCacheInvalidationEvent(
        List<String> shortCodes,
        String reason
) {
    public RouteCacheInvalidationEvent {
        shortCodes = shortCodes == null ? List.of() : List.copyOf(shortCodes);
    }

    public static RouteCacheInvalidationEvent single(String shortCode, String reason) {
        return new RouteCacheInvalidationEvent(List.of(shortCode), reason);
    }

    public static RouteCacheInvalidationEvent batch(List<String> shortCodes, String reason) {
        return new RouteCacheInvalidationEvent(shortCodes, reason);
    }
}
