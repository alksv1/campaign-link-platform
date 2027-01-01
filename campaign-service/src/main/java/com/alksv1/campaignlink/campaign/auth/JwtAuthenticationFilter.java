package com.alksv1.campaignlink.campaign.auth;

import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.auth.AuthRedisKeys;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private final JwtTokenCodec codec;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public JwtAuthenticationFilter(JwtTokenCodec codec, StringRedisTemplate redis, ObjectMapper json) {
        this.codec = codec;
        this.redis = redis;
        this.json = json;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getServletPath();
        if (path.isEmpty()) {
            path = request.getRequestURI().substring(request.getContextPath().length());
        }
        return !path.startsWith("/api/") || path.equals("/api/v1/auth/login");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            reject(response, 401, ErrorCode.UNAUTHORIZED);
            return;
        }
        JwtClaims claims;
        try {
            claims = codec.verify(header.substring(7));
            if (!Boolean.FALSE.equals(redis.hasKey(AuthRedisKeys.jwtBlacklistKey(claims.jti())))) {
                reject(response, 401, ErrorCode.UNAUTHORIZED);
                return;
            }
        } catch (IllegalArgumentException invalid) {
            reject(response, 401, ErrorCode.UNAUTHORIZED);
            return;
        } catch (DataAccessException unavailable) {
            log.warn("Failed to check JWT blacklist in Redis", unavailable);
            reject(response, 503, ErrorCode.INTERNAL_ERROR);
            return;
        }
        request.setAttribute("claims", claims);
        chain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, int status, ErrorCode code) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), ApiResponse.error(code, null, MDC.get(RequestIdFilter.MDC_KEY)));
    }
}
