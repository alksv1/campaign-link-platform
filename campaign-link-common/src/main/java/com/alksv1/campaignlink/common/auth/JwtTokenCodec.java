package com.alksv1.campaignlink.common.auth;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class JwtTokenCodec {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final String HEADER = ENCODER.encodeToString(
            "{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(US_ASCII));
    private final SecretKeySpec key;
    private final Clock clock;

    public JwtTokenCodec(String secret, Clock clock) {
        if (secret == null || secret.isBlank() || secret.getBytes(UTF_8).length < 32) {
            throw new IllegalArgumentException("HS256 requires at least 32 secret bytes");
        }
        this.key = new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256");
        this.clock = clock;
    }

    public String sign(JwtClaims claims) {
        var payload = Map.of("jti", claims.jti(), "userId", claims.userId(), "username", claims.username(),
                "iat", claims.issuedAt().getEpochSecond(), "exp", claims.expiresAt().getEpochSecond());
        String input = HEADER + "." + ENCODER.encodeToString(JSON.writeValueAsBytes(payload));
        return input + "." + ENCODER.encodeToString(mac(input));
    }

    public JwtClaims verify(String token) {
        try {
            String[] parts = token.split("\\.", -1);
            if (parts.length != 3 || !MessageDigest.isEqual(mac(parts[0] + "." + parts[1]), decode(parts[2]))) {
                throw new IllegalArgumentException("Invalid signature");
            }
            if (!"HS256".equals(json(parts[0]).get("alg"))) {
                throw new IllegalArgumentException("Unsupported algorithm");
            }
            var payload = json(parts[1]);
            Instant issued = Instant.ofEpochSecond(integer(payload.get("iat")));
            Instant expires = Instant.ofEpochSecond(integer(payload.get("exp")));
            if (!clock.instant().isBefore(expires) || !issued.isBefore(expires)) {
                throw new IllegalArgumentException("Invalid expiration");
            }
            return new JwtClaims(text(payload.get("jti")), integer(payload.get("userId")),
                    text(payload.get("username")), issued, expires);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid access token", invalid);
        }
    }

    private static byte[] decode(String part) {
        byte[] bytes = Base64.getUrlDecoder().decode(part);
        if (!ENCODER.encodeToString(bytes).equals(part)) {
            throw new IllegalArgumentException("Invalid base64url");
        }
        return bytes;
    }

    private static Map<String, Object> json(String part) {
        return JSON.readValue(decode(part), new TypeReference<>() {});
    }

    private static long integer(Object value) {
        if (value instanceof Long || value instanceof Integer) {
            return ((Number) value).longValue();
        }
        throw new IllegalArgumentException("Expected integer claim");
    }

    private static String text(Object value) {
        if (value instanceof String string && !string.isBlank()) {
            return string;
        }
        throw new IllegalArgumentException("Expected nonblank claim");
    }

    private byte[] mac(String input) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(input.getBytes(US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("HmacSHA256 unavailable", failure);
        }
    }
}
