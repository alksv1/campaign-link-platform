package com.alksv1.campaignlink.gateway;

import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.auth.AuthRedisKeys;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.cloud.nacos.discovery.enabled=false",
                "management.health.redis.enabled=false",
                "management.prometheus.metrics.export.enabled=true",
                "gateway.auth.secret=test-gateway-signing-secret-with-at-least-32-bytes"
        }
)
class GatewayRoutesAndFiltersIntegrationTest {

    private static final String OTHER_SECRET = "different-signing-secret-with-at-least-32-bytes-xx";

    private static HttpServer shortLinkServer;
    private static HttpServer campaignServer;
    private static volatile boolean serversStarted;

    private static final AtomicReference<CapturedRequest> LAST_SHORT_LINK_REQUEST = new AtomicReference<>();
    private static final AtomicReference<CapturedRequest> LAST_CAMPAIGN_REQUEST = new AtomicReference<>();
    private static final AtomicInteger INTERNAL_DOWNSTREAM_HITS = new AtomicInteger();

    @LocalServerPort
    private int port;

    @Autowired
    private JwtTokenCodec jwtTokenCodec;

    @Autowired
    private Clock clock;

    @MockitoBean
    private ReactiveStringRedisTemplate redisTemplate;

    private WebTestClient webTestClient;

    @DynamicPropertySource
    static void registerDownstreamServers(DynamicPropertyRegistry registry) {
        ensureServersStarted();
        registry.add("GATEWAY_SHORT_LINK_URI", () -> "http://127.0.0.1:" + shortLinkServer.getAddress().getPort());
        registry.add("GATEWAY_CAMPAIGN_URI", () -> "http://127.0.0.1:" + campaignServer.getAddress().getPort());
    }

    @AfterAll
    static synchronized void stopServers() {
        if (shortLinkServer != null) {
            shortLinkServer.stop(0);
            shortLinkServer = null;
        }
        if (campaignServer != null) {
            campaignServer.stop(0);
            campaignServer = null;
        }
        serversStarted = false;
    }

    @BeforeEach
    void setUp() {
        webTestClient = WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + port)
                .build();
        LAST_SHORT_LINK_REQUEST.set(null);
        LAST_CAMPAIGN_REQUEST.set(null);
        INTERNAL_DOWNSTREAM_HITS.set(0);
        reset(redisTemplate);
    }

    @Test
    void redirectRoutePassesWithoutAuthPreserving302HeadersAndStrippingUntrustedHeaders() {
        webTestClient.get()
                .uri("/r/AbCd1234")
                .header(InternalHeaders.REQUEST_ID, "trace-redirect-1")
                .header(InternalHeaders.INTERNAL_TOKEN, "spoofed-internal-token")
                .header(InternalHeaders.USER_ID, "999")
                .header(InternalHeaders.USERNAME, "spoofed-admin")
                .exchange()
                .expectStatus().isFound()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, "https://example.com/landing?code=AbCd1234")
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().values(InternalHeaders.REQUEST_ID,
                        values -> assertThat(values).containsExactly("trace-redirect-1"));

        CapturedRequest captured = LAST_SHORT_LINK_REQUEST.get();
        assertThat(captured).isNotNull();
        assertThat(captured.path()).isEqualTo("/r/AbCd1234");
        assertThat(captured.header(InternalHeaders.REQUEST_ID)).isEqualTo("trace-redirect-1");
        assertThat(captured.header(InternalHeaders.INTERNAL_TOKEN)).isNull();
        assertThat(captured.header(InternalHeaders.USER_ID)).isNull();
        assertThat(captured.header(InternalHeaders.USERNAME)).isNull();
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void blocksInternalEndpointsAtGatewayWith403JsonApiResponse() {
        for (String path : new String[]{"/internal", "/internal/", "/internal/v1/links", "/INTERNAL/v1/links"}) {
            webTestClient.get()
                    .uri(path)
                    .header(InternalHeaders.REQUEST_ID, "trace-internal")
                    .header(InternalHeaders.INTERNAL_TOKEN, "valid-token")
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                    .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                    .expectHeader().values(InternalHeaders.REQUEST_ID,
                            values -> assertThat(values).containsExactly("trace-internal"))
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("FORBIDDEN")
                    .jsonPath("$.requestId").isEqualTo("trace-internal");
        }
        assertThat(INTERNAL_DOWNSTREAM_HITS.get()).isZero();
        assertThat(LAST_SHORT_LINK_REQUEST.get()).isNull();
        assertThat(LAST_CAMPAIGN_REQUEST.get()).isNull();
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void blocksPercentEncodedMatrixAndTraversalInternalPathsAtGatewayWith403() {
        for (String path : new String[]{
                "/%69nternal/v1/links",
                "/%49nternal;x=1/v1/links",
                "/internal;foo=bar/v1/links",
                "/a/../%69nternal/v1/links",
                "/a/%2e%2e/%69nternal;x=1/v1/links",
                "/%2569nternal/v1/links",
                "/internal%3bx=1/v1/links"
        }) {
            webTestClient.get()
                    .uri(URI.create("http://127.0.0.1:" + port + path))
                    .header(InternalHeaders.REQUEST_ID, "trace-internal-bypass")
                    .header(InternalHeaders.INTERNAL_TOKEN, "valid-token")
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                    .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                    .expectHeader().values(InternalHeaders.REQUEST_ID,
                            values -> assertThat(values).containsExactly("trace-internal-bypass"))
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("FORBIDDEN")
                    .jsonPath("$.requestId").isEqualTo("trace-internal-bypass");
        }

        webTestClient.post()
                .uri(URI.create("http://127.0.0.1:" + port + "/%69nternal/v1/links"))
                .contentType(MediaType.APPLICATION_JSON)
                .header(InternalHeaders.REQUEST_ID, "trace-internal-post")
                .header(InternalHeaders.INTERNAL_TOKEN, "valid-token")
                .bodyValue("{\"requestId\":\"req-1\",\"bizType\":\"MARKETING\",\"bizId\":\"c1\",\"targetUrl\":\"https://example.com\"}")
                .exchange()
                .expectStatus().isForbidden()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectHeader().valueEquals(HttpHeaders.CACHE_CONTROL, "no-store")
                .expectHeader().values(InternalHeaders.REQUEST_ID,
                        values -> assertThat(values).containsExactly("trace-internal-post"))
                .expectBody()
                .jsonPath("$.code").isEqualTo("FORBIDDEN")
                .jsonPath("$.requestId").isEqualTo("trace-internal-post");

        assertThat(INTERNAL_DOWNSTREAM_HITS.get()).isZero();
        assertThat(LAST_SHORT_LINK_REQUEST.get()).isNull();
        assertThat(LAST_CAMPAIGN_REQUEST.get()).isNull();
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void loginPostIsExemptWhileLoginSubpathsAndOtherMethodsRequireJwt() {
        webTestClient.post()
                .uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .header(InternalHeaders.INTERNAL_TOKEN, "spoofed")
                .header(InternalHeaders.USER_ID, "777")
                .header(InternalHeaders.USERNAME, "spoofed")
                .bodyValue("{\"username\":\"admin\",\"password\":\"secret\"}")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists(InternalHeaders.REQUEST_ID)
                .expectBody()
                .jsonPath("$.code").isEqualTo("OK");

        CapturedRequest captured = LAST_CAMPAIGN_REQUEST.get();
        assertThat(captured).isNotNull();
        assertThat(captured.path()).isEqualTo("/api/v1/auth/login");
        assertThat(captured.header(InternalHeaders.REQUEST_ID)).isNotBlank();
        assertThat(captured.header(InternalHeaders.INTERNAL_TOKEN)).isNull();
        assertThat(captured.header(InternalHeaders.USER_ID)).isNull();
        assertThat(captured.header(InternalHeaders.USERNAME)).isNull();

        webTestClient.post()
                .uri("/api/v1/auth/login/evil")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");

        webTestClient.post()
                .uri("/api/v1/auth/login/")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");

        webTestClient.get()
                .uri("/api/v1/auth/login")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");

        verifyNoInteractions(redisTemplate);
    }

    @Test
    void rejectsMissingMalformedWrongSignatureExpiredBlacklistedAndRedisErrorTokens() {
        Instant now = clock.instant();
        String expiredToken = jwtTokenCodec.sign(new JwtClaims(
                "jti-expired", 1L, "admin", now.minusSeconds(120), now.minusSeconds(60)));
        String wrongSigToken = new JwtTokenCodec(OTHER_SECRET, clock).sign(new JwtClaims(
                "jti-other", 1L, "admin", now, now.plusSeconds(120)));
        String blacklistedToken = jwtTokenCodec.sign(new JwtClaims(
                "jti-revoked", 2L, "admin", now, now.plusSeconds(120)));
        String redisOutageToken = jwtTokenCodec.sign(new JwtClaims(
                "jti-outage", 3L, "admin", now, now.plusSeconds(120)));

        // Missing Authorization header
        webTestClient.get()
                .uri("/api/v1/campaigns")
                .header(InternalHeaders.REQUEST_ID, "req-missing")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().valueEquals(InternalHeaders.REQUEST_ID, "req-missing")
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.requestId").isEqualTo("req-missing");

        // Non-Bearer header
        webTestClient.get()
                .uri("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED");

        // Malformed, wrong-signature, expired tokens
        for (String badToken : new String[]{"not-a-jwt", wrongSigToken, expiredToken}) {
            webTestClient.get()
                    .uri("/api/v1/campaigns")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + badToken)
                    .exchange()
                    .expectStatus().isUnauthorized()
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        }

        // Blacklisted in Redis
        when(redisTemplate.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-revoked"))).thenReturn(Mono.just(Boolean.TRUE));
        webTestClient.get()
                .uri("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + blacklistedToken)
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHORIZED")
                .jsonPath("$.message").isEqualTo("Access token has been revoked");

        // Fail-closed when Redis lookup fails
        when(redisTemplate.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-outage")))
                .thenReturn(Mono.error(new RuntimeException("redis unavailable")));
        webTestClient.get()
                .uri("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + redisOutageToken)
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.code").isEqualTo("INTERNAL_ERROR");

        assertThat(LAST_CAMPAIGN_REQUEST.get()).isNull();
    }

    @Test
    void validJwtForwardsWithVerifiedUserHeadersAndStripsSpoofedHeaders() {
        Instant now = clock.instant();
        String validToken = jwtTokenCodec.sign(new JwtClaims(
                "jti-valid", 42L, "ops-admin", now, now.plusSeconds(300)));
        when(redisTemplate.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-valid"))).thenReturn(Mono.just(Boolean.FALSE));

        webTestClient.get()
                .uri("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + validToken)
                .header(InternalHeaders.REQUEST_ID, "trace-valid-42")
                .header(InternalHeaders.INTERNAL_TOKEN, "spoofed-internal-token")
                .header(InternalHeaders.USER_ID, "99999")
                .header(InternalHeaders.USERNAME, "spoofed-user")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().values(InternalHeaders.REQUEST_ID,
                        values -> assertThat(values).containsExactly("trace-valid-42"))
                .expectBody()
                .jsonPath("$.code").isEqualTo("OK");

        CapturedRequest captured = LAST_CAMPAIGN_REQUEST.get();
        assertThat(captured).isNotNull();
        assertThat(captured.path()).isEqualTo("/api/v1/campaigns");
        assertThat(captured.header(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + validToken);
        assertThat(captured.header(InternalHeaders.REQUEST_ID)).isEqualTo("trace-valid-42");
        assertThat(captured.header(InternalHeaders.INTERNAL_TOKEN)).isNull();
        assertThat(captured.header(InternalHeaders.USER_ID)).isEqualTo("42");
        assertThat(captured.header(InternalHeaders.USERNAME)).isEqualTo("ops-admin");
    }

    @Test
    void generatesRequestIdWhenAbsentOrUnsafeAndExposesActuatorEndpoints() {
        String generated = webTestClient.get()
                .uri("/r/AbCd1234")
                .exchange()
                .expectStatus().isFound()
                .returnResult(Void.class)
                .getResponseHeaders()
                .getFirst(InternalHeaders.REQUEST_ID);
        assertThat(generated).isNotBlank();
        assertThat(LAST_SHORT_LINK_REQUEST.get().header(InternalHeaders.REQUEST_ID)).isEqualTo(generated);

        String replaced = webTestClient.get()
                .uri("/r/AbCd1234")
                .header(InternalHeaders.REQUEST_ID, "bad id with spaces")
                .exchange()
                .expectStatus().isFound()
                .returnResult(Void.class)
                .getResponseHeaders()
                .getFirst(InternalHeaders.REQUEST_ID);
        assertThat(replaced).isNotBlank().isNotEqualTo("bad id with spaces");

        webTestClient.get().uri("/actuator/health").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        webTestClient.get().uri("/actuator/health/liveness").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        webTestClient.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        webTestClient.get().uri("/actuator/prometheus").exchange().expectStatus().isOk()
                .expectBody(String.class).value(body -> assertThat(body).contains("jvm_"));

        verifyNoInteractions(redisTemplate);
    }

    private static synchronized void ensureServersStarted() {
        if (serversStarted) {
            return;
        }
        try {
            shortLinkServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            shortLinkServer.createContext("/r/", exchange -> {
                LAST_SHORT_LINK_REQUEST.set(capture(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders()));
                exchange.getRequestBody().readAllBytes();
                String code = exchange.getRequestURI().getPath().substring("/r/".length());
                exchange.getResponseHeaders().set(HttpHeaders.LOCATION, "https://example.com/landing?code=" + code);
                exchange.getResponseHeaders().set(HttpHeaders.CACHE_CONTROL, "no-store");
                String reqId = exchange.getRequestHeaders().getFirst(InternalHeaders.REQUEST_ID);
                if (reqId != null) {
                    exchange.getResponseHeaders().set(InternalHeaders.REQUEST_ID, reqId);
                }
                exchange.sendResponseHeaders(302, -1);
                exchange.close();
            });
            shortLinkServer.createContext("/internal/", exchange -> {
                INTERNAL_DOWNSTREAM_HITS.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            shortLinkServer.start();

            campaignServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            campaignServer.createContext("/api/v1/", exchange -> {
                LAST_CAMPAIGN_REQUEST.set(capture(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders()));
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"code\":\"OK\",\"message\":\"OK\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
                String reqId = exchange.getRequestHeaders().getFirst(InternalHeaders.REQUEST_ID);
                if (reqId != null) {
                    exchange.getResponseHeaders().set(InternalHeaders.REQUEST_ID, reqId);
                }
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            campaignServer.createContext("/internal/", exchange -> {
                INTERNAL_DOWNSTREAM_HITS.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            });
            campaignServer.start();
            serversStarted = true;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to start mock downstream HTTP servers", ex);
        }
    }

    private static CapturedRequest capture(String method, String path, Headers headers) {
        Map<String, String> normalized = new ConcurrentHashMap<>();
        headers.forEach((key, values) -> {
            if (values != null && !values.isEmpty()) {
                normalized.put(key.toLowerCase(), values.getFirst());
            }
        });
        return new CapturedRequest(method, path, normalized);
    }

    private record CapturedRequest(String method, String path, Map<String, String> headers) {
        String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }
}
