package com.alksv1.campaignlink.shortlink.exception;

public class ShortLinkNotFoundException extends RuntimeException {

    private final String shortCode;

    public ShortLinkNotFoundException(String shortCode) {
        super("Short link not found: " + shortCode);
        this.shortCode = shortCode;
    }

    public String getShortCode() {
        return shortCode;
    }
}
