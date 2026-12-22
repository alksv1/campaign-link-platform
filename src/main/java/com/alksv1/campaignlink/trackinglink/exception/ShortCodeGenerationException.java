package com.alksv1.campaignlink.trackinglink.exception;

public class ShortCodeGenerationException extends RuntimeException {

    public ShortCodeGenerationException(int maxAttempts, Throwable cause) {
        super("短码生成失败，重试 " + maxAttempts + " 次后仍发生唯一键冲突", cause);
    }
}
