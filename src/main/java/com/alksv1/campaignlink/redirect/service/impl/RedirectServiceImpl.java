package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.ShortCodeGenerator;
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

/**
 * 短链跳转路由解析服务：
 * L1 Caffeine（含逻辑过期与 Redis 故障期陈旧兜底）-> Redis BitMap 布隆过滤器 -> 单机 Singleflight
 * -> L2 Redis（受 Resilience4j 熔断保护）-> MySQL 回源并发信号量限流 -> MySQL 单 SQL JOIN 查询。
 */
@Service
public class RedirectServiceImpl implements RedirectService {

    public static final String L1_REFRESH_REQUESTS_METRIC = "campaignlink.cache.l1.refresh.requests";
    public static final String RESULT_TAG = "result";

    private static final Logger log = LoggerFactory.getLogger(RedirectServiceImpl.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_BLOCKED = "BLOCKED";

    private final RouteSnapshotMapper routeSnapshotMapper;
    private final LocalRouteCache localRouteCache;
    private final RouteBloomFilter routeBloomFilter;
    private final RedisRouteCache redisRouteCache;
    private final RouteSingleflight routeSingleflight;
    private final RouteDbBacksourceLimiter routeDbBacksourceLimiter;
    private final RedisCircuitBreaker redisCircuitBreaker;
    private final Executor l1RefreshExecutor;
    private final Clock clock;

    private final Set<String> refreshInFlight = ConcurrentHashMap.newKeySet();
    private final Counter refreshSuccessCounter;
    private final Counter refreshEvictedCounter;
    private final Counter refreshCoalescedCounter;
    private final Counter refreshSkippedCircuitOpenCounter;
    private final Counter refreshRejectedQueueFullCounter;
    private final Counter refreshFailedCounter;

    @Autowired
    public RedirectServiceImpl(
            RouteSnapshotMapper routeSnapshotMapper,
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
        this.routeSnapshotMapper = Objects.requireNonNull(routeSnapshotMapper, "routeSnapshotMapper must not be null");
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

        this.refreshSuccessCounter = registerRefreshCounter(meterRegistry, "success");
        this.refreshEvictedCounter = registerRefreshCounter(meterRegistry, "evicted");
        this.refreshCoalescedCounter = registerRefreshCounter(meterRegistry, "coalesced");
        this.refreshSkippedCircuitOpenCounter = registerRefreshCounter(meterRegistry, "skipped_circuit_open");
        this.refreshRejectedQueueFullCounter = registerRefreshCounter(meterRegistry, "rejected_queue_full");
        this.refreshFailedCounter = registerRefreshCounter(meterRegistry, "failed");
    }

    @Override
    public RedirectTarget resolve(String shortCode) {
        if (!ShortCodeGenerator.isValid(shortCode)) {
            throw new TrackingLinkNotFoundException(shortCode);
        }
        LocalRouteCache.LookupResult lookupResult = localRouteCache.lookup(shortCode);
        RouteSnapshot snapshot = switch (lookupResult.status()) {
            case FRESH_HIT -> lookupResult.snapshot();
            case STALE_HIT -> {
                triggerAsyncRefresh(shortCode);
                yield lookupResult.snapshot();
            }
            case MISS, BYPASS -> {
                if (!routeBloomFilter.mightContain(shortCode)) {
                    throw new TrackingLinkNotFoundException(shortCode);
                }
                yield routeSingleflight.execute(shortCode, () -> loadFromL2OrDatabase(shortCode));
            }
        };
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
            log.warn("L1 路由缓存后台异步刷新队列已满，保留现有陈旧条目: shortCode={}", shortCode);
        } catch (RuntimeException exception) {
            refreshInFlight.remove(shortCode);
            refreshFailedCounter.increment();
            log.warn("提交 L1 路由缓存后台异步刷新任务失败，保留现有陈旧条目: shortCode={}", shortCode, exception);
        }
    }

    private void refreshRouteInBackground(String shortCode) {
        try {
            if (redisCircuitBreaker.isOpen()) {
                refreshSkippedCircuitOpenCounter.increment();
                return;
            }
            routeSingleflight.execute(shortCode, () -> loadFromL2OrDatabase(shortCode));
            refreshSuccessCounter.increment();
        } catch (TrackingLinkNotFoundException notFoundException) {
            localRouteCache.evict(shortCode);
            refreshEvictedCounter.increment();
        } catch (RouteBacksourceOverloadedException overloadedException) {
            refreshFailedCounter.increment();
            log.debug(
                    "L1 路由缓存后台异步刷新遇 MySQL 回源过载，保留现有陈旧条目: shortCode={}, retryAfterSeconds={}",
                    shortCode,
                    overloadedException.getRetryAfterSeconds()
            );
        } catch (RuntimeException exception) {
            refreshFailedCounter.increment();
            log.warn("L1 路由缓存后台异步刷新失败，保留现有陈旧条目: shortCode={}", shortCode, exception);
        } finally {
            refreshInFlight.remove(shortCode);
        }
    }

    private RouteSnapshot loadFromL2OrDatabase(String shortCode) {
        long localGeneration = localRouteCache.currentInvalidationGeneration(shortCode);

        Optional<RouteSnapshot> cached = redisRouteCache.get(shortCode);
        if (cached.isPresent()) {
            RouteSnapshot snapshot = cached.get();
            localRouteCache.putIfUnchanged(snapshot, localGeneration);
            return snapshot;
        }

        long redisInvalidationVersion = redisRouteCache.currentInvalidationVersion(shortCode);
        RouteSnapshot snapshot = routeDbBacksourceLimiter.execute(
                shortCode,
                () -> routeSnapshotMapper.selectByShortCode(shortCode)
        );
        if (snapshot == null || !Objects.equals(shortCode, snapshot.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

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
        if (STATUS_BLOCKED.equals(snapshot.campaignStatus())) {
            throw RedirectUnavailableException.campaignNotActive(STATUS_BLOCKED);
        }
        if (!STATUS_ACTIVE.equals(snapshot.linkStatus())) {
            throw RedirectUnavailableException.trackingLinkNotActive(snapshot.linkStatus());
        }
        if (!STATUS_ACTIVE.equals(snapshot.campaignStatus())) {
            throw RedirectUnavailableException.campaignNotActive(snapshot.campaignStatus());
        }

        LocalDateTime now = LocalDateTime.now(clock);
        if (snapshot.startAt() != null && now.isBefore(snapshot.startAt())) {
            throw RedirectUnavailableException.campaignNotStarted(snapshot.startAt());
        }
        if (snapshot.endAt() != null && now.isAfter(snapshot.endAt())) {
            throw RedirectUnavailableException.campaignExpired(snapshot.endAt());
        }

        return snapshot.toRedirectTarget();
    }

    private static Counter registerRefreshCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(L1_REFRESH_REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache background refresh outcomes")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
