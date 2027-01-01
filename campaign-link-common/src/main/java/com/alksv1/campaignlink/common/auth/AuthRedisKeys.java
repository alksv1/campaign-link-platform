package com.alksv1.campaignlink.common.auth;

public final class AuthRedisKeys {
    private AuthRedisKeys() {
    }

    public static String jwtBlacklistKey(String jti) {
        return "auth:jwt:blacklist:" + jti;
    }
}
