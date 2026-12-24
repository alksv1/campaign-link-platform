package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.campaign.dto.CampaignResponse;
import com.alksv1.campaignlink.campaign.service.CampaignService;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.trackinglink.dto.TrackingLinkResponse;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import com.alksv1.campaignlink.trackinglink.service.TrackingLinkService;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;

@Service
public class RedirectServiceImpl implements RedirectService {

    private static final String STATUS_ACTIVE = "ACTIVE";

    private final TrackingLinkService trackingLinkService;
    private final CampaignService campaignService;
    private final LocalRouteCache localRouteCache;
    private final RedisRouteCache redisRouteCache;
    private final RouteSingleflight routeSingleflight;
    private final Clock clock;

    public RedirectServiceImpl(
            TrackingLinkService trackingLinkService,
            CampaignService campaignService,
            LocalRouteCache localRouteCache,
            RedisRouteCache redisRouteCache,
            RouteSingleflight routeSingleflight,
            Clock clock
    ) {
        this.trackingLinkService = trackingLinkService;
        this.campaignService = campaignService;
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.routeSingleflight = Objects.requireNonNull(routeSingleflight, "routeSingleflight must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * 按 L1 Caffeine -> 单机 Singleflight 合并 -> L2 Redis -> MySQL 链路解析路由快照，并逐级回填缓存：
     * 1. L1 命中：零锁、0 次查 Redis、0 次查 MySQL，直接校验状态与时间窗后返回；
     * 2. L1 未命中：按 {@code shortCode} 进入单机 Singleflight 合并同机并发回源，仅由领跑线程执行 L2/DB 回源；
     * 3. 领跑线程回源（L2 命中回填 L1，L2 未命中查 MySQL 并依次回填 L2 与 L1，404 不回填任何缓存），
     *    全部线程共享同一快照后独立校验状态与时间窗返回。
     */
    @Override
    public RedirectTarget resolve(String shortCode) {
        RouteSnapshot snapshot = localRouteCache.get(shortCode)
                .orElseGet(() -> routeSingleflight.execute(shortCode, () -> loadFromL2OrDatabase(shortCode)));

        return validateAndBuildTarget(snapshot);
    }

    private RouteSnapshot loadFromL2OrDatabase(String shortCode) {
        // 在 L1 MISS 后、访问 L2 Redis 与 MySQL 之前采样当前失效代次，
        // 避免并发读在写失效（evict / evictAll）之后把旧快照重新回填进本机 L1。
        long generation = localRouteCache.currentInvalidationGeneration();
        return redisRouteCache.get(shortCode)
                .map(snapshot -> {
                    localRouteCache.putIfUnchanged(snapshot, generation);
                    return snapshot;
                })
                .orElseGet(() -> loadFromDatabaseAndPopulateCaches(shortCode, generation));
    }

    private RouteSnapshot loadFromDatabaseAndPopulateCaches(String shortCode, long generation) {
        TrackingLinkResponse trackingLink = trackingLinkService.getByShortCode(shortCode);
        if (!Objects.equals(shortCode, trackingLink.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

        CampaignResponse campaign = campaignService.getById(trackingLink.campaignId());
        RouteSnapshot snapshot = RouteSnapshot.from(trackingLink, campaign);
        // 先回填共享 L2 Redis，再按失效代次条件回填本机 L1 Caffeine，与写失效“先删 L2 再删 L1”的层级顺序保持一致
        redisRouteCache.put(snapshot);
        localRouteCache.putIfUnchanged(snapshot, generation);
        return snapshot;
    }

    private RedirectTarget validateAndBuildTarget(RouteSnapshot snapshot) {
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
}
