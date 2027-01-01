package com.alksv1.campaignlink.shortlink.controller;

import com.alksv1.campaignlink.common.api.InternalHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:internal_controller_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "management.health.redis.enabled=false",
        "short-link.cache.bloom.enabled=false",
        "short-link.internal-auth.token=test-secret-token-123"
})
@AutoConfigureMockMvc
class InternalShortLinkControllerAndFilterTest {

    private static final String VALID_TOKEN = "test-secret-token-123";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM short_link");
    }

    @Test
    void enforcesInternalTokenAuthOnlyOnInternalEndpointsAndPropagatesRequestId() throws Exception {
        // Missing token -> 401 INTERNAL_AUTH_FAILED
        mvc.perform(get("/internal/v1/links/AbCd1234")
                        .header(InternalHeaders.REQUEST_ID, "trace-401-missing"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string(InternalHeaders.REQUEST_ID, "trace-401-missing"))
                .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_FAILED"))
                .andExpect(jsonPath("$.requestId").value("trace-401-missing"));

        // Wrong token -> 401 INTERNAL_AUTH_FAILED
        mvc.perform(post("/internal/v1/links")
                        .header(InternalHeaders.INTERNAL_TOKEN, "wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists(InternalHeaders.REQUEST_ID))
                .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_FAILED"));

        // Public endpoints MUST NOT be blocked by InternalTokenAuthFilter
        mvc.perform(get("/r/internal"))
                .andExpect(status().isNotFound())
                .andExpect(header().exists(InternalHeaders.REQUEST_ID))
                .andExpect(jsonPath("$.code").value("SHORT_LINK_NOT_FOUND"));

        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk());

        // Unsafe X-Request-Id with spaces/control chars is replaced with a fresh UUID
        MvcResult sanitized = mvc.perform(get("/r/NoSuch01")
                        .header(InternalHeaders.REQUEST_ID, "bad header\r\nvalue"))
                .andExpect(status().isNotFound())
                .andReturn();
        String responseRequestId = sanitized.getResponse().getHeader(InternalHeaders.REQUEST_ID);
        assertThat(responseRequestId).isNotBlank().doesNotContain("bad header");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/internal;x=1/v1/links", "/%69nternal/v1/links", "/INTERNAL/v1/links",
            "//internal/v1/links", "/r/../internal/v1/links", "/r/%2e%2e/%69nternal;x=1/v1/links"
    })
    void rejectsUnauthenticatedInternalPaths(String path) throws Exception {
        mvc.perform(post(URI.create("http://localhost" + path)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INTERNAL_AUTH_FAILED"));
    }

    @Test
    void executesFullInternalCrudIdempotencyAndBatchSyncLifecycle() throws Exception {
        String createBody = """
                {
                  "requestId": "req-ctrl-1",
                  "appId": "default",
                  "bizType": "MARKETING",
                  "bizId": "camp-100",
                  "targetUrl": "https://example.com/landing?v=1"
                }
                """;

        MvcResult firstCreate = mvc.perform(post("/internal/v1/links")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .header(InternalHeaders.REQUEST_ID, "req-trace-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", matchesPattern("/internal/v1/links/[0-9A-Za-z]{8}")))
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.requestId").value("req-trace-1"))
                .andExpect(jsonPath("$.data.requestId").value("req-ctrl-1"))
                .andExpect(jsonPath("$.data.shortCode", matchesPattern("^[0-9A-Za-z]{8}$")))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.policyStatus").value("NORMAL"))
                .andReturn();

        String shortCode = extractField(firstCreate.getResponse().getContentAsString(), "shortCode");

        // Idempotent replay returns exact same shortCode
        mvc.perform(post("/internal/v1/links")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.shortCode").value(shortCode));

        // GET by shortCode
        mvc.perform(get("/internal/v1/links/{shortCode}", shortCode)
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetUrl").value("https://example.com/landing?v=1"));

        // PUT target-url
        mvc.perform(put("/internal/v1/links/{shortCode}/target-url", shortCode)
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetUrl":"https://example.com/landing?v=2"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetUrl").value("https://example.com/landing?v=2"));

        // PATCH status -> DISABLED
        mvc.perform(patch("/internal/v1/links/{shortCode}/status", shortCode)
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"status":"DISABLED"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DISABLED"))
                .andExpect(jsonPath("$.data.policyStatus").value("NORMAL"));

        // POST batch-sync -> BLOCKED v1
        mvc.perform(post("/internal/v1/links/batch-sync")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "appId": "default",
                                  "bizType": "MARKETING",
                                  "bizId": "camp-100",
                                  "syncVersion": 1,
                                  "policyStatus": "BLOCKED",
                                  "updateWindow": false
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.applied").value(true))
                .andExpect(jsonPath("$.data.affectedCount").value(1));

        // Stale v1 ignored
        mvc.perform(post("/internal/v1/links/batch-sync")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "appId": "default",
                                  "bizType": "MARKETING",
                                  "bizId": "camp-100",
                                  "syncVersion": 1,
                                  "policyStatus": "NORMAL",
                                  "updateWindow": false
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.applied").value(false))
                .andExpect(jsonPath("$.data.affectedCount").value(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"targetUrl\":\"javascript:alert(1)\"}",
            "{\"targetUrl\":\"http://127.0.0.1/admin\"}",
            "{\"targetUrl\":\"http://localhost:8080/internal\"}",
            "{\"targetUrl\":\"http://169.254.169.254/latest/meta-data/\"}",
            "{\"targetUrl\":\"https://user:pass@example.com/\"}",
            "{\"targetUrl\":\"\"}"
    })
    void rejectsUnsafeTargetUrlsOnHotUpdate(String body) throws Exception {
        mvc.perform(put("/internal/v1/links/AbCd1234/target-url")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    @Test
    void returnsBadRequestOnMalformedJsonAndInvalidCreateWindow() throws Exception {
        mvc.perform(post("/internal/v1/links")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mvc.perform(post("/internal/v1/links")
                        .header(InternalHeaders.INTERNAL_TOKEN, VALID_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "requestId": "req-bad-win",
                                  "bizType": "MARKETING",
                                  "bizId": "camp-1",
                                  "targetUrl": "https://example.com/ok",
                                  "validFrom": "2026-08-10T00:00:00",
                                  "validUntil": "2026-08-01T00:00:00"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private static String extractField(String json, String fieldName) {
        String needle = "\"" + fieldName + "\":\"";
        int start = json.indexOf(needle) + needle.length();
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }
}
