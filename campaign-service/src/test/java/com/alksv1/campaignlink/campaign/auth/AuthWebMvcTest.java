package com.alksv1.campaignlink.campaign.auth;

import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AuthController.class)
class AuthWebMvcTest {
    @Autowired MockMvc mvc;
    @MockitoBean AdminMapper admins;
    @MockitoBean BCryptPasswordEncoder passwords;
    @MockitoBean JwtTokenCodec codec;
    @MockitoBean StringRedisTemplate redis;

    @Test
    void rejectsMissingInvalidAndBlacklistedTokensAndPropagatesRequestId() throws Exception {
        mvc.perform(get("/api/v1/auth/me").header("X-Request-Id", "trace"))
                .andExpect(status().isUnauthorized()).andExpect(header().string("X-Request-Id", "trace"))
                .andExpect(jsonPath("$.requestId").value("trace"));
        when(codec.verify("bad")).thenThrow(new IllegalArgumentException());
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer bad"))
                .andExpect(status().isUnauthorized());
        validToken();
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer good"))
                .andExpect(jsonPath("$.data.username").value("user"));
        when(redis.hasKey("auth:jwt:blacklist:id")).thenReturn(true);
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer good"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @SuppressWarnings("unchecked")
    void logoutUsesRemainingTtlAndRedisFailuresFailClosed() throws Exception {
        validToken();
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer good")).andExpect(status().isOk());
        verify(values).set(eq("auth:jwt:blacklist:id"), eq("1"),
                argThat((Duration ttl) -> ttl.isPositive() && ttl.compareTo(Duration.ofSeconds(60)) <= 0));
        var outage = new DataAccessResourceFailureException("offline");
        doThrow(outage).when(values).set(anyString(), anyString(), any(Duration.class));
        mvc.perform(post("/api/v1/auth/logout").header("Authorization", "Bearer good"))
                .andExpect(status().isServiceUnavailable());
        when(redis.hasKey(anyString())).thenThrow(outage);
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer good"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void translatesMissingRoutesUnsupportedMethodsAndMalformedBodies() throws Exception {
        mvc.perform(get("/definitely-missing").header("X-Request-Id", "trace-404"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.requestId").value("trace-404"));
        mvc.perform(delete("/api/v1/auth/login").header("X-Request-Id", "trace-405"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.requestId").value("trace-405"));
        mvc.perform(post("/api/v1/auth/login").contentType("application/json").content("{bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private void validToken() {
        Instant now = Instant.now();
        when(codec.verify("good")).thenReturn(new JwtClaims("id", 7L, "user", now, now.plusSeconds(60)));
    }
}
