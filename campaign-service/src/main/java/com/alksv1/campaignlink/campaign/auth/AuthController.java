package com.alksv1.campaignlink.campaign.auth;

import com.alksv1.campaignlink.campaign.web.ApiException;
import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.auth.AuthRedisKeys;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    public record Login(@NotBlank String username, @NotBlank String password) {}
    public record Token(String accessToken, String tokenType, Instant expiresAt, long userId, String username) {}
    public record User(long userId, String username) {}

    private final AdminMapper admins;
    private final BCryptPasswordEncoder passwords;
    private final JwtTokenCodec tokens;
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final Duration ttl;

    public AuthController(AdminMapper admins, BCryptPasswordEncoder passwords, JwtTokenCodec tokens,
                          StringRedisTemplate redis, Clock clock, @Value("${campaign.auth.ttl}") Duration ttl) {
        this.admins = admins;
        this.passwords = passwords;
        this.tokens = tokens;
        this.redis = redis;
        this.clock = clock;
        this.ttl = ttl;
    }

    @PostMapping("/login")
    public ApiResponse<Token> login(@RequestBody @Valid Login login) {
        var admin = admins.find(login.username());
        if (admin == null || !"ACTIVE".equals(admin.status()) || !passwords.matches(login.password(), admin.passwordHash())) {
            throw new ApiException(ErrorCode.UNAUTHORIZED);
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var claims = new JwtClaims(UUID.randomUUID().toString(), admin.id(), admin.username(), now, now.plus(ttl));
        var token = new Token(tokens.sign(claims), "Bearer", claims.expiresAt(), admin.id(), admin.username());
        return ApiResponse.ok(token, MDC.get(RequestIdFilter.MDC_KEY));
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(@RequestAttribute("claims") JwtClaims claims) {
        Duration remaining = Duration.between(clock.instant(), claims.expiresAt());
        if (remaining.isPositive()) {
            redis.opsForValue().set(AuthRedisKeys.jwtBlacklistKey(claims.jti()), "1", remaining);
        }
        return ApiResponse.ok(null, MDC.get(RequestIdFilter.MDC_KEY));
    }

    @GetMapping("/me")
    public ApiResponse<User> me(@RequestAttribute("claims") JwtClaims claims) {
        return ApiResponse.ok(new User(claims.userId(), claims.username()), MDC.get(RequestIdFilter.MDC_KEY));
    }
}
