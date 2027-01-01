package com.alksv1.campaignlink.shortlink.redirect;

import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.click.ClickEventCommand;
import com.alksv1.campaignlink.shortlink.click.ClickStatsEventPublisher;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.shortlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.shortlink.redirect.controller.RedirectController;
import com.alksv1.campaignlink.shortlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.shortlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.shortlink.redirect.service.impl.RedirectServiceImpl;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedirectControllerAndServiceTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-06-15T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void controllerRecordsClickOnGetOnlyAndIgnoresPublisherErrors() {
        RedirectService service = mock(RedirectService.class);
        ClickStatsEventPublisher publisher = mock(ClickStatsEventPublisher.class);
        RedirectController controller = new RedirectController(service, publisher);

        RedirectTarget target = new RedirectTarget("AbCd1234", "https://example.com/ok", "default", "MARKETING", "camp-1");
        when(service.resolve("AbCd1234")).thenReturn(target);

        MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/r/AbCd1234");
        getReq.addHeader(HttpHeaders.USER_AGENT, "curl/8.7.1");
        ResponseEntity<Void> getResp = controller.redirect("AbCd1234", getReq);
        assertThat(getResp.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(getResp.getHeaders().getLocation().toASCIIString()).isEqualTo("https://example.com/ok");
        assertThat(getResp.getHeaders().getCacheControl()).contains("no-store");
        verify(publisher).recordClick(new ClickEventCommand("default", "MARKETING", "camp-1", "AbCd1234", "curl/8.7.1"));

        // HEAD does NOT record click
        MockHttpServletRequest headReq = new MockHttpServletRequest("HEAD", "/r/AbCd1234");
        ResponseEntity<Void> headResp = controller.redirect("AbCd1234", headReq);
        assertThat(headResp.getStatusCode()).isEqualTo(HttpStatus.FOUND);
        verify(publisher).recordClick(any()); // still only once

        // Publisher failure does NOT fail 302
        doThrow(new RuntimeException("queue error")).when(publisher).recordClick(any());
        ResponseEntity<Void> resilientResp = controller.redirect("AbCd1234", getReq);
        assertThat(resilientResp.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    }

    @Test
    void evaluatesPolicyBlockedDisabledAndTimeWindowRulesInStrictOrder() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ShortLinkMapper mapper = mock(ShortLinkMapper.class);
        LocalRouteCache l1 = new LocalRouteCache(new L1RouteCacheProperties(true, 100, 30), registry);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteSingleflight sf = new RouteSingleflight(new SingleflightProperties(true), registry);
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 10, Duration.ofMillis(10), 1), registry
        );
        RedisCircuitBreaker cb = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2), registry, FIXED_CLOCK
        );

        RedirectServiceImpl service = new RedirectServiceImpl(
                mapper, l1, bloom, l2, sf, limiter, cb, Runnable::run, registry, FIXED_CLOCK
        );

        // Invalid shortCode rejected before touching caches/DB
        assertThatThrownBy(() -> service.resolve("short"))
                .isInstanceOf(ShortLinkNotFoundException.class);
        verifyNoInteractions(bloom, l2, mapper);

        // BLOCKED takes priority even if link status is DISABLED
        l1.put(snapshot("Block001", ShortLinkStatus.DISABLED, ShortLinkPolicyStatus.BLOCKED, null, null));
        assertThatThrownBy(() -> service.resolve("Block001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .extracting(ex -> ((RedirectUnavailableException) ex).getErrorCode())
                .isEqualTo(ErrorCode.SHORT_LINK_BLOCKED);

        // DISABLED with NORMAL policy -> SHORT_LINK_DISABLED
        l1.put(snapshot("Disab001", ShortLinkStatus.DISABLED, ShortLinkPolicyStatus.NORMAL, null, null));
        assertThatThrownBy(() -> service.resolve("Disab001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .extracting(ex -> ((RedirectUnavailableException) ex).getErrorCode())
                .isEqualTo(ErrorCode.SHORT_LINK_DISABLED);

        // Not started -> SHORT_LINK_NOT_STARTED
        LocalDateTime future = LocalDateTime.of(2026, 6, 15, 11, 0, 0);
        l1.put(snapshot("Futur001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, future, null));
        assertThatThrownBy(() -> service.resolve("Futur001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .extracting(ex -> ((RedirectUnavailableException) ex).getErrorCode())
                .isEqualTo(ErrorCode.SHORT_LINK_NOT_STARTED);

        // Expired -> SHORT_LINK_EXPIRED
        LocalDateTime past = LocalDateTime.of(2026, 6, 15, 9, 0, 0);
        l1.put(snapshot("Expir001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, past));
        assertThatThrownBy(() -> service.resolve("Expir001"))
                .isInstanceOf(RedirectUnavailableException.class)
                .extracting(ex -> ((RedirectUnavailableException) ex).getErrorCode())
                .isEqualTo(ErrorCode.SHORT_LINK_EXPIRED);

        // Active inside window -> 302
        l1.put(snapshot("Valid001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, past, future));
        RedirectTarget resolved = service.resolve("Valid001");
        assertThat(resolved.targetUrl()).isEqualTo("https://example.com/Valid001");
    }

    @Test
    void handlesBloomRejectionL2HitStaleRefreshOutcomesAndDbOverload() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicLong nanos = new AtomicLong(0L);
        Ticker ticker = nanos::get;

        ShortLinkMapper mapper = mock(ShortLinkMapper.class);
        L1RouteCacheProperties l1Props = new L1RouteCacheProperties(true, 100, 10, true, 300, 0, 2, 16);
        LocalRouteCache l1 = new LocalRouteCache(l1Props, registry, ticker, max -> 0L);
        RouteBloomFilter bloom = mock(RouteBloomFilter.class);
        RedisRouteCache l2 = mock(RedisRouteCache.class);
        RouteSingleflight sf = new RouteSingleflight(new SingleflightProperties(true), registry);
        RouteDbBacksourceLimiter limiter = mock(RouteDbBacksourceLimiter.class);
        RedisCircuitBreaker cb = mock(RedisCircuitBreaker.class);

        when(limiter.execute(any(), any())).thenAnswer(inv -> ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        when(l2.putIfUnchanged(any(), anyLong())).thenReturn(RedisRouteCache.BackfillStatus.WRITTEN);

        RedirectServiceImpl service = new RedirectServiceImpl(
                mapper, l1, bloom, l2, sf, limiter, cb, Runnable::run, registry, FIXED_CLOCK
        );

        // Bloom rejects -> 404 without L2 or DB call
        when(bloom.mightContain("MissB001")).thenReturn(false);
        assertThatThrownBy(() -> service.resolve("MissB001")).isInstanceOf(ShortLinkNotFoundException.class);
        verify(l2, never()).get("MissB001");

        // Bloom passes, L2 hits -> populates L1
        RouteSnapshot l2Snap = snapshot("HitL2001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, null);
        when(bloom.mightContain("HitL2001")).thenReturn(true);
        when(l2.get("HitL2001")).thenReturn(Optional.of(l2Snap));
        assertThat(service.resolve("HitL2001").shortCode()).isEqualTo("HitL2001");
        assertThat(l1.lookup("HitL2001").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);

        // Advance time past logical TTL -> STALE_HIT triggers async refresh success
        nanos.addAndGet(Duration.ofSeconds(15).toNanos());
        when(cb.isOpen()).thenReturn(false);
        assertThat(service.resolve("HitL2001").shortCode()).isEqualTo("HitL2001");
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "success").counter().count())
                .isEqualTo(1.0);

        // Advance again, circuit open -> refresh skipped
        nanos.addAndGet(Duration.ofSeconds(15).toNanos());
        when(cb.isOpen()).thenReturn(true);
        assertThat(service.resolve("HitL2001").shortCode()).isEqualTo("HitL2001");
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "skipped_circuit_open").counter().count())
                .isEqualTo(1.0);

        // Stale refresh when link deleted in DB -> evicts L1
        when(cb.isOpen()).thenReturn(false);
        when(l2.get("HitL2001")).thenReturn(Optional.empty());
        when(mapper.findByShortCode("HitL2001")).thenReturn(null);
        assertThat(service.resolve("HitL2001").shortCode()).isEqualTo("HitL2001");
        assertThat(l1.lookup("HitL2001").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "evicted").counter().count())
                .isEqualTo(1.0);

        // Queue full rejection on background refresh
        Executor rejectingExecutor = cmd -> {
            throw new RejectedExecutionException("queue full");
        };
        RedirectServiceImpl rejectingService = new RedirectServiceImpl(
                mapper, l1, bloom, l2, sf, limiter, cb, rejectingExecutor, registry, FIXED_CLOCK
        );
        l1.put(snapshot("RejQ0001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, null));
        nanos.addAndGet(Duration.ofSeconds(15).toNanos());
        assertThat(rejectingService.resolve("RejQ0001").shortCode()).isEqualTo("RejQ0001");
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "rejected_queue_full").counter().count())
                .isEqualTo(1.0);

        // DB backsource overloaded -> 503 RouteBacksourceOverloadedException
        when(bloom.mightContain("OverL001")).thenReturn(true);
        when(l2.get("OverL001")).thenReturn(Optional.empty());
        doThrow(new RouteBacksourceOverloadedException("OverL001", 2)).when(limiter).execute(any(), any());
        assertThatThrownBy(() -> service.resolve("OverL001"))
                .isInstanceOf(RouteBacksourceOverloadedException.class);
        assertThat(registry.get(RedirectServiceImpl.REQUESTS_METRIC).tag("result", "overloaded").counter().count())
                .isEqualTo(1.0);

        // Background refresh coalescing & failure outcomes
        java.util.List<Runnable> deferredTasks = new java.util.ArrayList<>();
        RedirectServiceImpl deferredService = new RedirectServiceImpl(
                mapper, l1, bloom, l2, sf, limiter, cb, deferredTasks::add, registry, FIXED_CLOCK
        );
        l1.put(snapshot("Coal0001", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, null));
        nanos.addAndGet(Duration.ofSeconds(15).toNanos());
        when(cb.isOpen()).thenReturn(false);
        assertThat(deferredService.resolve("Coal0001").shortCode()).isEqualTo("Coal0001");
        assertThat(deferredService.resolve("Coal0001").shortCode()).isEqualTo("Coal0001");
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "coalesced").counter().count())
                .isEqualTo(1.0);
        // Running queued task hits overloaded limiter -> increments failed and clears inFlight
        when(l2.get("Coal0001")).thenReturn(Optional.empty());
        deferredTasks.forEach(Runnable::run);
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "failed").counter().count())
                .isEqualTo(1.0);

        // Executor throwing non-rejection RuntimeException increments failed
        RedirectServiceImpl throwingExecService = new RedirectServiceImpl(
                mapper, l1, bloom, l2, sf, limiter, cb, cmd -> {
                    throw new IllegalStateException("exec broken");
                }, registry, FIXED_CLOCK
        );
        assertThat(throwingExecService.resolve("Coal0001").shortCode()).isEqualTo("Coal0001");
        assertThat(registry.get(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC).tag("result", "failed").counter().count())
                .isEqualTo(2.0);
    }

    private static RouteSnapshot snapshot(
            String code,
            ShortLinkStatus status,
            ShortLinkPolicyStatus policyStatus,
            LocalDateTime validFrom,
            LocalDateTime validUntil
    ) {
        return new RouteSnapshot(
                code, "https://example.com/" + code, status, policyStatus, validFrom, validUntil, "default", "MARKETING", "camp-1"
        );
    }
}
