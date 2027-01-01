package com.alksv1.campaignlink.common.auth;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenCodecTest {
    private static final String SECRET = "0123456789abcdef".repeat(2);
    private final Instant now = Instant.parse("2026-10-10T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final JwtTokenCodec codec = new JwtTokenCodec(SECRET, clock);
    private final JwtClaims claims = new JwtClaims("unique", 42L, "admin", now, now.plusSeconds(10));

    @Test
    void roundTripsAndRejectsAtExactExpiration() {
        String token = codec.sign(claims);
        assertThat(token).doesNotContain("=");
        assertThat(codec.verify(token)).isEqualTo(claims);
        assertThat(AuthRedisKeys.jwtBlacklistKey(claims.jti())).isEqualTo("auth:jwt:blacklist:unique");
        var expired = new JwtTokenCodec(SECRET, Clock.fixed(claims.expiresAt(), ZoneOffset.UTC));
        assertThatThrownBy(() -> expired.verify(token)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsWeakSecretsAndTampering() {
        for (String secret : List.of(" ", " ".repeat(32), "x".repeat(31))) {
            assertThatThrownBy(() -> new JwtTokenCodec(secret, clock)).isInstanceOf(IllegalArgumentException.class);
        }
        String token = codec.sign(claims);
        for (String bad : List.of("", "one.two", "x" + token, token + "=", token + ".x", "...")) {
            assertThatThrownBy(() -> codec.verify(bad)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsOtherAlgorithmsAndMalformedSignedClaims() throws Exception {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String[] parts = codec.sign(claims).split("\\.");
        String badHeader = encoder.encodeToString("{\"alg\":\"none\"}".getBytes(UTF_8));
        String badClaims = encoder.encodeToString("{\"iat\":1,\"exp\":1.5}".getBytes(UTF_8));
        for (String input : List.of(badHeader + "." + parts[1], parts[0] + "." + badClaims)) {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(UTF_8), "HmacSHA256"));
            String token = input + "." + encoder.encodeToString(mac.doFinal(input.getBytes(UTF_8)));
            assertThatThrownBy(() -> codec.verify(token)).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
