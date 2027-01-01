package com.alksv1.campaignlink.common.util;

public final class ShortCodeValidator {

    public static final int SHORT_CODE_LENGTH = 8;
    public static final String BASE62_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private ShortCodeValidator() {
    }

    public static boolean isValid(String shortCode) {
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

    public static String requireValid(String shortCode) {
        if (!isValid(shortCode)) {
            throw new IllegalArgumentException("Short code must be an 8-character Base62 string");
        }
        return shortCode;
    }
}
