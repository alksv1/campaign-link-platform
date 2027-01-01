package com.alksv1.campaignlink.shortlink.exception;

public class ShortCodeGenerationException extends RuntimeException {

    public ShortCodeGenerationException(int attempts, Throwable cause) {
        super("Failed to allocate unique short code after " + attempts + " attempts", cause);
    }
}
