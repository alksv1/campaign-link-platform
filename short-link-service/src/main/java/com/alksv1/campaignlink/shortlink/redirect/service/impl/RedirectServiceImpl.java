package com.alksv1.campaignlink.shortlink.redirect.service.impl;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.common.util.ShortCodeValidator;
import com.alksv1.campaignlink.shortlink.entity.ShortLink;
import com.alksv1.campaignlink.shortlink.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.shortlink.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.shortlink.exception.ShortLinkNotFoundException;
import com.alksv1.campaignlink.shortlink.mapper.ShortLinkMapper;
import com.alksv1.campaignlink.shortlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.shortlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.shortlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.shortlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.shortlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.shortlink.redirect.service.RedirectService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Service
public class RedirectServiceImpl implements RedirectService {

    public static final String REQUESTS_METRIC = "redirect.requests";
    public static final String L1_REFRESH_REQUESTS_METRIC = "redirect.cache.l1.refresh.requests";
    public static final String RESULT_TAG = "result";

    private static final Logger log = LoggerFactory.getLogger(RedirectServiceImpl.class);

    private final ShortLinkMapper shortLinkMapper;
    private final LocalRouteCache localRouteCache;
    private final RouteBloomFilter routeBloomFilter;
    private final RedisRouteCache redisRouteCache;
    private final RouteSingleflight routeSingleflight;
    private final RouteDbBacksourceLimiter routeDbBacksourceLimiter;
    private final RedisCircuitBreaker redisCircuitBreaker;
    private final Executor l1RefreshExecutor;
    private final Clock clock;

    private final Set<String> refreshInFlight = ConcurrentHashMap.newKeySet();
    private final Counter foundCounter;
    private final Counter notFoundCounter;
    private final Counter blockedCounter;
    private final Counter disabledCounter;
    private final Counter notStartedCounter;
    private final Counter expiredCounter;
    private final Counter overloadedCounter;

    private final Counter refreshSuccessCounter;
    private final Counter refreshEvictedCounter;
    private final Counter refreshCoalescedCounter;
    private final Counter refreshSkippedCircuitOpenCounter;
    private final Counter refreshRejectedQueueFullCounter;
    private final Counter refreshFailedCounter;

    @Autowired
    public RedirectServiceImpl(
            ShortLinkMapper shortLinkMapper,
            LocalRouteCache localRouteCache,
            RouteBloomFilter routeBloomFilter,
            RedisRouteCache redisRouteCache,
            RouteSingleflight routeSingleflight,
            RouteDbBacksourceLimiter routeDbBacksourceLimiter,
            RedisCircuitBreaker redisCircuitBreaker,
            @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN) Executor l1RefreshExecutor,
            MeterRegistry meterRegistry,
            Clock clock
    ) {
        this.shortLinkMapper = Objects.requireNonNull(shortLinkMapper, "shortLinkMapper must not be null");
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.routeSingleflight = Objects.requireNonNull(routeSingleflight, "routeSingleflight must not be null");
        this.routeDbBacksourceLimiter = Objects.requireNonNull(
                routeDbBacksourceLimiter,
                "routeDbBacksourceLimiter must not be null"
        );
        this.redisCircuitBreaker = Objects.requireNonNull(redisCircuitBreaker, "redisCircuitBreaker must not be null");
        this.l1RefreshExecutor = Objects.requireNonNull(l1RefreshExecutor, "l1RefreshExecutor must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");

        this.foundCounter = registerRedirectCounter(meterRegistry, "found");
        this.notFoundCounter = registerRedirectCounter(meterRegistry, "not_found");
        this.blockedCounter = registerRedirectCounter(meterRegistry, "blocked");
        this.disabledCounter = registerRedirectCounter(meterRegistry, "disabled");
        this.notStartedCounter = registerRedirectCounter(meterRegistry, "not_started");
        this.expiredCounter = registerRedirectCounter(meterRegistry, "expired");
        this.overloadedCounter = registerRedirectCounter(meterRegistry, "overloaded");

        this.refreshSuccessCounter = registerRefreshCounter(meterRegistry, "success");
        this.refreshEvictedCounter = registerRefreshCounter(meterRegistry, "evicted");
        this.refreshCoalescedCounter = registerRefreshCounter(meterRegistry, "coalesced");
        this.refreshSkippedCircuitOpenCounter = registerRefreshCounter(meterRegistry, "skipped_circuit_open");
        this.refreshRejectedQueueFullCounter = registerRefreshCounter(meterRegistry, "rejected_queue_full");
        this.refreshFailedCounter = registerRefreshCounter(meterRegistry, "failed");
    }

    @Override
    public RedirectTarget resolve(String shortCode) {
        if (!ShortCodeValidator.isValid(shortCode)) {
            notFoundCounter.increment();
            throw new ShortLinkNotFoundException(shortCode);
        }
        RouteSnapshot snapshot;
        try {
            LocalRouteCache.LookupResult lookupResult = localRouteCache.lookup(shortCode);
            snapshot = switch (lookupResult.status()) {
                case FRESH_HIT -> lookupResult.snapshot();
                case STALE_HIT -> {
                    triggerAsyncRefresh(shortCode);
                    yield lookupResult.snapshot();
                }
                case MISS, BYPASS -> {
                    if (!routeBloomFilter.mightContain(shortCode)) {
                        throw new ShortLinkNotFoundException(shortCode);
                    }
                    yield loadRoute(shortCode);
                }
            };
        } catch (ShortLinkNotFoundException exception) {
            notFoundCounter.increment();
            throw exception;
        } catch (RouteBacksourceOverloadedException exception) {
            overloadedCounter.increment();
            throw exception;
        }
        return validateAndBuildTarget(snapshot);
    }

    private void triggerAsyncRefresh(String shortCode) {
        if (redisCircuitBreaker.isOpen()) {
            refreshSkippedCircuitOpenCounter.increment();
            return;
        }
        if (!refreshInFlight.add(shortCode)) {
            refreshCoalescedCounter.increment();
            return;
        }
        try {
            l1RefreshExecutor.execute(() -> refreshRouteInBackground(shortCode));
        } catch (RejectedExecutionException rejectedException) {
            refreshInFlight.remove(shortCode);
            refreshRejectedQueueFullCounter.increment();
            log.warn("L1 background refresh queue full; keeping existing stale entry: shortCode={}", shortCode);
        } catch (RuntimeException exception) {
            refreshInFlight.remove(shortCode);
            refreshFailedCounter.increment();
            log.warn("Failed to submit L1 background refresh task: shortCode={}", shortCode, exception);
        }
    }

    private void refreshRouteInBackground(String shortCode) {
        try {
            if (redisCircuitBreaker.isOpen()) {
                refreshSkippedCircuitOpenCounter.increment();
                return;
            }
            loadRoute(shortCode);
            refreshSuccessCounter.increment();
        } catch (ShortLinkNotFoundException notFoundException) {
            localRouteCache.evict(shortCode);
            refreshEvictedCounter.increment();
        } catch (RouteBacksourceOverloadedException overloadedException) {
            refreshFailedCounter.increment();
            log.debug(
                    "L1 background refresh hit DB backsource overload; keeping stale entry: shortCode={}, retryAfterSeconds={}",
                    shortCode,
                    overloadedException.getRetryAfterSeconds()
            );
        } catch (RuntimeException exception) {
            refreshFailedCounter.increment();
            log.warn("L1 background refresh failed; keeping stale entry: shortCode={}", shortCode, exception);
        } finally {
            refreshInFlight.remove(shortCode);
        }
    }

    private RouteSnapshot loadRoute(String shortCode) {
        long generation = localRouteCache.currentInvalidationGeneration(shortCode);
        return routeSingleflight.execute(shortCode, generation, () -> loadFromL2OrDatabase(shortCode, generation));
    }

    private RouteSnapshot loadFromL2OrDatabase(String shortCode, long localGeneration) {
        Optional<RouteSnapshot> cached = redisRouteCache.get(shortCode);
        if (cached.isPresent()) {
            RouteSnapshot snapshot = cached.get();
            localRouteCache.putIfUnchanged(snapshot, localGeneration);
            return snapshot;
        }

        long redisInvalidationVersion = redisRouteCache.currentInvalidationVersion(shortCode);
        ShortLink link = routeDbBacksourceLimiter.execute(
                shortCode,
                () -> shortLinkMapper.findByShortCode(shortCode)
        );
        if (link == null || !Objects.equals(shortCode, link.getShortCode())) {
            throw new ShortLinkNotFoundException(shortCode);
        }
        RouteSnapshot snapshot = link.toRouteSnapshot();

        if (localRouteCache.currentInvalidationGeneration(shortCode) != localGeneration) {
            localRouteCache.putIfUnchanged(snapshot, localGeneration);
            return snapshot;
        }

        if (redisRouteCache.putIfUnchanged(snapshot, redisInvalidationVersion)
                != RedisRouteCache.BackfillStatus.SKIPPED_STALE) {
            localRouteCache.putIfUnchanged(snapshot, localGeneration);
        }
        return snapshot;
    }

    private RedirectTarget validateAndBuildTarget(RouteSnapshot snapshot) {
        if (snapshot.policyStatus() == ShortLinkPolicyStatus.BLOCKED) {
            blockedCounter.increment();
            throw RedirectUnavailableException.blocked();
        }
        if (snapshot.status() == ShortLinkStatus.DISABLED) {
            disabledCounter.increment();
            throw RedirectUnavailableException.disabled();
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (snapshot.validFrom() != null && now.isBefore(snapshot.validFrom())) {
            notStartedCounter.increment();
            throw RedirectUnavailableException.notStarted(snapshot.validFrom());
        }
        if (snapshot.validUntil() != null && now.isAfter(snapshot.validUntil())) {
            expiredCounter.increment();
            throw RedirectUnavailableException.expired(snapshot.validUntil());
        }

        foundCounter.increment();
        return snapshot.toRedirectTarget();
    }

    private static Counter registerRedirectCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of short link redirect resolution outcomes")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerRefreshCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(L1_REFRESH_REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache background refresh outcomes")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
