package com.alksv1.campaignlink.shortlink.exception;

public class ShortLinkNotFoundException extends RuntimeException {

    public ShortLinkNotFoundException(String shortCode) {
        super("短链不存在，短码为 " + shortCode);
    }
}
