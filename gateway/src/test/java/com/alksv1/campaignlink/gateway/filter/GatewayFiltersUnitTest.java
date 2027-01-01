package com.alksv1.campaignlink.gateway.filter;

import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.auth.AuthRedisKeys;
import com.alksv1.campaignlink.common.auth.JwtClaims;
import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import com.alksv1.campaignlink.gateway.config.GatewayAuthProperties;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayFiltersUnitTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneOffset.UTC);
    private static final String SECRET = "unit-test-signing-secret-with-at-least-32-bytes";

    private final GatewayErrorWriter errorWriter = new GatewayErrorWriter(JsonMapper.builder().build());

    @Test
    void filterOrderChainIsExplicitAndStrict() {
        var requestIdFilter = new RequestIdGatewayFilter();
        var internalFilter = new InternalPathBlockGatewayFilter(errorWriter);
        var jwtFilter = new JwtAuthGatewayFilter(
                new JwtTokenCodec(SECRET, FIXED_CLOCK),
                mock(ReactiveStringRedisTemplate.class),
                errorWriter
        );

        assertThat(requestIdFilter.getOrder()).isLessThan(internalFilter.getOrder());
        assertThat(internalFilter.getOrder()).isLessThan(jwtFilter.getOrder());
    }

    @Test
    void requestIdSanitizationHandlesBoundariesAndUnsafeChars() {
        String maxValid = "a".repeat(64);
        assertThat(RequestIdGatewayFilter.resolveRequestId("  " + maxValid + "  ")).isEqualTo(maxValid);
        assertThat(RequestIdGatewayFilter.resolveRequestId("a".repeat(65))).hasSize(36);
        assertThat(RequestIdGatewayFilter.resolveRequestId(null)).hasSize(36);
        assertThat(RequestIdGatewayFilter.resolveRequestId("   ")).hasSize(36);
        assertThat(RequestIdGatewayFilter.resolveRequestId("bad\r\nid")).hasSize(36);
        assertThat(RequestIdGatewayFilter.resolveRequestId("bad id")).hasSize(36);
        assertThat(RequestIdGatewayFilter.resolveRequestId("non-ascii-\u00E9")).hasSize(36);
    }

    @Test
    void internalPathBlockCatchesTraversalDoubleSlashAndMatrixParams() {
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("//internal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/r/../internal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/./internal;v=1/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/../../internal")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/r/internal")).isFalse();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/api/v1/campaigns")).isFalse();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("")).isFalse();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment(null)).isFalse();

        var filter = new InternalPathBlockGatewayFilter(errorWriter);
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/r/../internal/v1/links").header(InternalHeaders.REQUEST_ID, "req-1"));
        AtomicBoolean called = new AtomicBoolean(false);
        filter.filter(exchange, ex -> {
            called.set(true);
            return Mono.empty();
        }).block();
        assertThat(called).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getBodyAsString().block()).contains("\"code\":\"FORBIDDEN\"");
    }

    @Test
    void internalPathBlockCatchesPercentEncodedMatrixTraversalAndMalformedPaths() {
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%69nternal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%49nternal;x=1/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal;foo=bar/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/a/../%69nternal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/a/%2e%2e/%69nternal;x=1/v1/links"))
                .isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%2569nternal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal%3bx=1/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/;x=1/internal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%2finternal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal%2fv1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/\\internal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%5cinternal/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal/..")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%ZZ/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/%69nternal/%2")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/internal%00/v1/links")).isTrue();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/r/100%25off")).isFalse();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/r/internal")).isFalse();
        assertThat(InternalPathBlockGatewayFilter.startsWithInternalSegment("/actuator/health")).isFalse();

        var filter = new InternalPathBlockGatewayFilter(errorWriter);
        for (String bypassPath : new String[]{
                "/%69nternal/v1/links",
                "/%49nternal;x=1/v1/links",
                "/internal;foo=bar/v1/links",
                "/a/../%69nternal/v1/links",
                "/%2569nternal/v1/links",
                "/a/%2e%2e/%69nternal;x=1/v1/links"
        }) {
            var exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.method(HttpMethod.GET, URI.create(bypassPath))
                            .header(InternalHeaders.REQUEST_ID, "req-encoded-block"));
            assertThat(exchange.getRequest().getURI().getRawPath()).isEqualTo(bypassPath);
            AtomicBoolean called = new AtomicBoolean(false);
            filter.filter(exchange, ex -> {
                called.set(true);
                return Mono.empty();
            }).block();
            assertThat(called).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store");
            assertThat(exchange.getResponse().getBodyAsString().block()).contains("\"code\":\"FORBIDDEN\"");
        }

        // Valid percent-encoded non-internal path passes cleanly
        var allowedExchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.GET, URI.create("/r/100%25off")));
        AtomicBoolean allowedCalled = new AtomicBoolean(false);
        filter.filter(allowedExchange, ex -> {
            allowedCalled.set(true);
            return Mono.empty();
        }).block();
        assertThat(allowedCalled).isTrue();
    }

    @Test
    void jwtFilterHandlesExemptionsEmptyRedisAndSyncRedisFailuresFailClosed() {
        var codec = new JwtTokenCodec(SECRET, FIXED_CLOCK);
        var redis = mock(ReactiveStringRedisTemplate.class);
        var filter = new JwtAuthGatewayFilter(codec, redis, errorWriter);

        // Exempt paths
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.get("/r/AbCd1234")))).isTrue();
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.get("/actuator/health")))).isTrue();
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/auth/login")))).isTrue();

        // Non-exempt paths & traversal attempts
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/auth/login")))).isFalse();
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/auth/login/evil")))).isFalse();
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.post("/api/v1/auth/login;jsessionid=1")))).isFalse();
        assertThat(JwtAuthGatewayFilter.isExempt(
                MockServerWebExchange.from(MockServerHttpRequest.get("/r/../api/v1/campaigns")))).isFalse();

        String token = codec.sign(new JwtClaims(
                "jti-empty", 7L, "alice", FIXED_CLOCK.instant(), FIXED_CLOCK.instant().plusSeconds(60)));
        when(redis.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-empty"))).thenReturn(Mono.empty());

        var emptyExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
        GatewayFilterChain neverChain = ex -> Mono.error(new AssertionError("Should not invoke downstream"));
        filter.filter(emptyExchange, neverChain).block();
        assertThat(emptyExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        String syncErrToken = codec.sign(new JwtClaims(
                "jti-sync-err", 7L, "alice", FIXED_CLOCK.instant(), FIXED_CLOCK.instant().plusSeconds(60)));
        when(redis.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-sync-err")))
                .thenThrow(new IllegalStateException("pool closed"));
        var syncErrExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + syncErrToken));
        filter.filter(syncErrExchange, neverChain).block();
        assertThat(syncErrExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // Allowed path strips X-Internal-Token and injects X-User-Id & X-Username
        String okToken = codec.sign(new JwtClaims(
                "jti-ok", 9L, "bob", FIXED_CLOCK.instant(), FIXED_CLOCK.instant().plusSeconds(60)));
        when(redis.hasKey(AuthRedisKeys.jwtBlacklistKey("jti-ok"))).thenReturn(Mono.just(Boolean.FALSE));
        var okExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/campaigns")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + okToken)
                .header(InternalHeaders.INTERNAL_TOKEN, "spoofed")
                .header(InternalHeaders.USER_ID, "1")
                .header(InternalHeaders.USERNAME, "mallory"));
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();
        filter.filter(okExchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        }).block();
        assertThat(forwarded.get()).isNotNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(InternalHeaders.INTERNAL_TOKEN)).isNull();
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(InternalHeaders.USER_ID)).isEqualTo("9");
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(InternalHeaders.USERNAME)).isEqualTo("bob");
        assertThat(forwarded.get().getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                .isEqualTo("Bearer " + okToken);
    }

    @Test
    void errorWriterHandlesCommittedResponsesAndPropertiesRejectBlankSecret() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/internal/v1/links"));
        exchange.getResponse().setComplete().block();
        errorWriter.write(exchange, HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "blocked").block();
        assertThat(exchange.getResponse().isCommitted()).isTrue();

        assertThatThrownBy(() -> new GatewayAuthProperties(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayAuthProperties("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(new GatewayAuthProperties(SECRET).secret()).isEqualTo(SECRET);
    }
}
