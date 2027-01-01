package com.alksv1.campaignlink.gateway.filter;

import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.auth.AuthRedisKeys;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.Locale;
import java.util.Objects;

@Component
@Order(JwtAuthGatewayFilter.ORDER)
public class JwtAuthGatewayFilter implements GlobalFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 20;
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String LOGIN_PATH = "/api/v1/auth/login";
    private static final Logger log = LoggerFactory.getLogger(JwtAuthGatewayFilter.class);

    private final JwtTokenCodec jwtTokenCodec;
    private final ReactiveStringRedisTemplate redisTemplate;
    private final GatewayErrorWriter errorWriter;

    public JwtAuthGatewayFilter(
            JwtTokenCodec jwtTokenCodec,
            ReactiveStringRedisTemplate redisTemplate,
            GatewayErrorWriter errorWriter
    ) {
        this.jwtTokenCodec = Objects.requireNonNull(jwtTokenCodec, "jwtTokenCodec must not be null");
        this.redisTemplate = Objects.requireNonNull(redisTemplate, "redisTemplate must not be null");
        this.errorWriter = Objects.requireNonNull(errorWriter, "errorWriter must not be null");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (isExempt(exchange)) {
            return chain.filter(exchange);
        }

        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null || !authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return errorWriter.write(
                    exchange,
                    HttpStatus.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED,
                    "Missing or invalid Authorization header"
            );
        }

        JwtClaims claims;
        try {
            claims = jwtTokenCodec.verify(authorization.substring(BEARER_PREFIX.length()));
        } catch (IllegalArgumentException invalid) {
            return errorWriter.write(
                    exchange,
                    HttpStatus.UNAUTHORIZED,
                    ErrorCode.UNAUTHORIZED,
                    "Invalid or expired access token"
            );
        }

        return checkBlacklist(claims.jti())
                .flatMap(status -> switch (status) {
                    case ALLOWED -> {
                        ServerWebExchange mutated = exchange.mutate()
                                .request(builder -> builder.headers(headers -> {
                                    headers.remove(InternalHeaders.INTERNAL_TOKEN);
                                    headers.set(InternalHeaders.USER_ID, String.valueOf(claims.userId()));
                                    headers.set(InternalHeaders.USERNAME, claims.username());
                                }))
                                .build();
                        yield chain.filter(mutated);
                    }
                    case REVOKED -> errorWriter.write(
                            exchange,
                            HttpStatus.UNAUTHORIZED,
                            ErrorCode.UNAUTHORIZED,
                            "Access token has been revoked"
                    );
                    case UNAVAILABLE -> errorWriter.write(
                            exchange,
                            HttpStatus.SERVICE_UNAVAILABLE,
                            ErrorCode.INTERNAL_ERROR,
                            "Authentication service temporarily unavailable"
                    );
                });
    }

    private Mono<BlacklistStatus> checkBlacklist(String jti) {
        String key = AuthRedisKeys.jwtBlacklistKey(jti);
        return Mono.defer(() -> redisTemplate.hasKey(key))
                .map(blacklisted -> Boolean.FALSE.equals(blacklisted)
                        ? BlacklistStatus.ALLOWED
                        : BlacklistStatus.REVOKED)
                .switchIfEmpty(Mono.just(BlacklistStatus.UNAVAILABLE))
                .onErrorResume(ex -> {
                    log.warn("Failed to check JWT blacklist in Redis; failing closed: key={}", key, ex);
                    return Mono.just(BlacklistStatus.UNAVAILABLE);
                });
    }

    static boolean isExempt(ServerWebExchange exchange) {
        String rawPath = exchange.getRequest().getURI().getRawPath();
        String appPath = exchange.getRequest().getPath().pathWithinApplication().value();
        if (containsUnsafePathTokens(rawPath) || containsUnsafePathTokens(appPath)) {
            return false;
        }
        if (appPath.equals("/r") || appPath.startsWith("/r/")) {
            return true;
        }
        if (appPath.equals("/actuator") || appPath.startsWith("/actuator/")) {
            return true;
        }
        return HttpMethod.POST.equals(exchange.getRequest().getMethod())
                && LOGIN_PATH.equals(appPath)
                && LOGIN_PATH.equals(rawPath);
    }

    private static boolean containsUnsafePathTokens(String path) {
        if (path == null || path.isEmpty()) {
            return true;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.contains("..") || lower.contains("%2e") || lower.contains(";") || lower.contains("\\");
    }

    private enum BlacklistStatus {
        ALLOWED,
        REVOKED,
        UNAVAILABLE
    }
}
