package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class RouteSingleflightAndLimiterTest {

    @Test
    void singleflightCoalescesConcurrentLoadsPropagatesExceptionsAndSupportsBypass() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteSingleflight singleflight = new RouteSingleflight(new SingleflightProperties(true), registry);
        RouteSnapshot expected = new RouteSnapshot(
                "SfCode01", "https://example.com/sf", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL,
                null, null, "default", "MARKETING", "camp-1"
        );

        CountDownLatch leaderEntered = new CountDownLatch(1);
        CountDownLatch releaseLeader = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RouteSnapshot> f1 = pool.submit(() -> singleflight.execute("SfCode01", () -> {
                calls.incrementAndGet();
                leaderEntered.countDown();
                awaitRelease(releaseLeader);
                return expected;
            }));
            assertThat(leaderEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<RouteSnapshot> f2 = pool.submit(() -> singleflight.execute("SfCode01", () -> {
                calls.incrementAndGet();
                return expected;
            }));

            awaitFollower(registry);
            releaseLeader.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
            assertThat(f2.get(5, TimeUnit.SECONDS)).isEqualTo(expected);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            releaseLeader.countDown();
            pool.shutdownNow();
        }

        // Propagates unchecked exception cleanly
        assertThatThrownBy(() -> singleflight.execute("Err00001", () -> {
            throw new ShortLinkNotFoundException("Err00001");
        })).isInstanceOf(ShortLinkNotFoundException.class);

        // Blank code & disabled singleflight bypass
        assertThat(singleflight.execute(" ", () -> expected)).isEqualTo(expected);
        RouteSingleflight disabled = new RouteSingleflight(new SingleflightProperties(false), registry);
        assertThat(disabled.execute("SfCode01", () -> expected)).isEqualTo(expected);
    }

    @Test
    void completingOldGenerationKeepsNewGenerationAvailableToFollowers() throws Exception {
        var registry = new SimpleMeterRegistry();
        var singleflight = new RouteSingleflight(new SingleflightProperties(true), registry);
        var oldStarted = new CountDownLatch(1);
        var newStarted = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        var releaseNew = new CountDownLatch(1);
        String code = "Same0001";
        var oldRoute = new RouteSnapshot(code, "https://example.com/old", ShortLinkStatus.ACTIVE,
                ShortLinkPolicyStatus.NORMAL, null, null, "default", "MARKETING", "camp-1");
        var newRoute = new RouteSnapshot(code, "https://example.com/new", ShortLinkStatus.ACTIVE,
                ShortLinkPolicyStatus.NORMAL, null, null, "default", "MARKETING", "camp-1");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var oldLoad = pool.submit(() -> singleflight.execute(code, 1L, () -> {
                oldStarted.countDown();
                awaitRelease(releaseOld);
                return oldRoute;
            }));
            assertThat(oldStarted.await(3, TimeUnit.SECONDS)).isTrue();
            var newLoad = pool.submit(() -> singleflight.execute(code, 2L, () -> {
                newStarted.countDown();
                awaitRelease(releaseNew);
                return newRoute;
            }));
            assertThat(newStarted.await(3, TimeUnit.SECONDS)).isTrue();
            releaseOld.countDown();
            assertThat(oldLoad.get(3, TimeUnit.SECONDS)).isEqualTo(oldRoute);

            var follower = pool.submit(() -> singleflight.execute(code, 2L, () -> {
                throw new AssertionError("Expected to join the second load");
            }));
            awaitFollower(registry);
            releaseNew.countDown();
            assertThat(newLoad.get(3, TimeUnit.SECONDS)).isEqualTo(newRoute);
            assertThat(follower.get(3, TimeUnit.SECONDS)).isEqualTo(newRoute);
            assertThat(registry.get(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
        } finally {
            releaseOld.countDown();
            releaseNew.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void sharesFailureWithWaitingRequestAndAllowsFreshRetry() throws Exception {
        var registry = new SimpleMeterRegistry();
        var singleflight = new RouteSingleflight(new SingleflightProperties(true), registry);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failure = new ShortLinkNotFoundException("Err00001");
        var retry = new RouteSnapshot(
                "Err00001", "https://example.com/retry", ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL,
                null, null, "default", "MARKETING", "camp-1"
        );

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var leader = pool.submit(() -> singleflight.execute("Err00001", () -> {
                entered.countDown();
                awaitRelease(release);
                throw failure;
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var follower = pool.submit(() -> singleflight.execute("Err00001", () -> retry));
            awaitFollower(registry);
            release.countDown();
            assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCause(failure);
            assertThatThrownBy(() -> follower.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).hasCause(failure);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(singleflight.execute("Err00001", () -> retry)).isEqualTo(retry);
    }

    private static void awaitFollower(SimpleMeterRegistry registry) {
        var coalesced = registry.get(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, "coalesced").counter();
        await().atMost(Duration.ofSeconds(3)).until(() -> coalesced.count() == 1);
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for the load to be released");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void limiterEnforcesMaxConcurrentIdempotentPermitReleaseAndBypass() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        RouteDbBacksourceLimiter limiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofMillis(10), 2),
                registry
        );
        assertThat(limiter.isEnabled()).isTrue();
        assertThat(limiter.maxConcurrent()).isEqualTo(1);
        assertThat(limiter.retryAfterSeconds()).isEqualTo(2);
        assertThat(limiter.availablePermits()).isEqualTo(1);

        RouteDbBacksourceLimiter.Permit permit = limiter.tryAcquire("Code0001").orElseThrow();
        assertThat(limiter.inFlight()).isEqualTo(1);
        assertThat(limiter.availablePermits()).isZero();

        // Second acquire rejects with RouteBacksourceOverloadedException
        assertThatThrownBy(() -> limiter.execute("Code0002", () -> "db"))
                .isInstanceOf(RouteBacksourceOverloadedException.class)
                .extracting(ex -> ((RouteBacksourceOverloadedException) ex).getRetryAfterSeconds())
                .isEqualTo(2);

        // Closing twice is idempotent (no permit inflation!)
        permit.close();
        permit.close();
        assertThat(limiter.inFlight()).isZero();
        assertThat(limiter.availablePermits()).isEqualTo(1);
        assertThat(limiter.execute(() -> "ok")).isEqualTo("ok");

        // Disabled limiter bypasses
        RouteDbBacksourceLimiter disabled = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(false, 1, Duration.ofMillis(10), 1),
                registry
        );
        assertThat(disabled.execute("Code0003", () -> "bypassed")).isEqualTo("bypassed");

        // Interrupted while waiting on exhausted limiter restores interrupt flag and returns empty
        RouteDbBacksourceLimiter waitLimiter = new RouteDbBacksourceLimiter(
                new DbBacksourceLimiterProperties(true, 1, Duration.ofSeconds(5), 1),
                new SimpleMeterRegistry()
        );
        try (RouteDbBacksourceLimiter.Permit held = waitLimiter.tryAcquire("Hold0001").orElseThrow()) {
            Thread.currentThread().interrupt();
            try {
                assertThat(waitLimiter.tryAcquire("Wait0001")).isEmpty();
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
        }
    }
}
