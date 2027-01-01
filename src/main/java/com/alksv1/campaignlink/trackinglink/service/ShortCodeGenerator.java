package com.alksv1.campaignlink.trackinglink.service;

public interface ShortCodeGenerator {

    int SHORT_CODE_LENGTH = 8;
    String BASE62_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    static boolean isValid(String shortCode) {
        if (shortCode == null || shortCode.length() != SHORT_CODE_LENGTH) {
            return false;
        }
        for (int i = 0; i < SHORT_CODE_LENGTH; i++) {
            if (BASE62_ALPHABET.indexOf(shortCode.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    String generate(long campaignId, String targetUrl);

    String generate(long campaignId, String targetUrl, String salt);
}
