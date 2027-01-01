package com.alksv1.campaignlink.common.auth;

import java.time.Instant;

public record JwtClaims(String jti, Long userId, String username, Instant issuedAt, Instant expiresAt) {
}
