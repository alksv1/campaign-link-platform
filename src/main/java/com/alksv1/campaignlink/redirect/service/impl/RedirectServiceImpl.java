package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

@Service
public class RedirectServiceImpl implements RedirectService {

    private static final String STATUS_ACTIVE = "ACTIVE";

    private final RouteSnapshotMapper routeSnapshotMapper;
    private final LocalRouteCache localRouteCache;
    private final RouteBloomFilter routeBloomFilter;
    private final RedisRouteCache redisRouteCache;
    private final RouteSingleflight routeSingleflight;
    private final RouteDistributedLock routeDistributedLock;
    private final RouteDbBacksourceLimiter routeDbBacksourceLimiter;
    private final Clock clock;
    private final BackoffSleeper backoffSleeper;

    @Autowired
    public RedirectServiceImpl(
            RouteSnapshotMapper routeSnapshotMapper,
            LocalRouteCache localRouteCache,
            RouteBloomFilter routeBloomFilter,
            RedisRouteCache redisRouteCache,
            RouteSingleflight routeSingleflight,
            RouteDistributedLock routeDistributedLock,
            RouteDbBacksourceLimiter routeDbBacksourceLimiter,
            Clock clock
    ) {
        this(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                clock,
                Thread::sleep
        );
    }

    public RedirectServiceImpl(
            RouteSnapshotMapper routeSnapshotMapper,
            LocalRouteCache localRouteCache,
            RouteBloomFilter routeBloomFilter,
            RedisRouteCache redisRouteCache,
            RouteSingleflight routeSingleflight,
            RouteDistributedLock routeDistributedLock,
            RouteDbBacksourceLimiter routeDbBacksourceLimiter,
            Clock clock,
            BackoffSleeper backoffSleeper
    ) {
        this.routeSnapshotMapper = Objects.requireNonNull(routeSnapshotMapper, "routeSnapshotMapper must not be null");
        this.localRouteCache = Objects.requireNonNull(localRouteCache, "localRouteCache must not be null");
        this.routeBloomFilter = Objects.requireNonNull(routeBloomFilter, "routeBloomFilter must not be null");
        this.redisRouteCache = Objects.requireNonNull(redisRouteCache, "redisRouteCache must not be null");
        this.routeSingleflight = Objects.requireNonNull(routeSingleflight, "routeSingleflight must not be null");
        this.routeDistributedLock = Objects.requireNonNull(routeDistributedLock, "routeDistributedLock must not be null");
        this.routeDbBacksourceLimiter = Objects.requireNonNull(
                routeDbBacksourceLimiter,
                "routeDbBacksourceLimiter must not be null"
        );
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.backoffSleeper = Objects.requireNonNull(backoffSleeper, "backoffSleeper must not be null");
    }

    /**
     * 按 L1 Caffeine -> Redis BitMap 布隆过滤器 -> 单机 Singleflight 合并 -> L2 Redis -> 跨实例 Redis 分布式锁（含 Double-Check）
     * -> MySQL 回源并发限流 -> MySQL 链路解析路由快照，并逐级回填缓存：
     * 1. L1 命中：零锁、0 次查 Redis、0 次查 MySQL，不触碰回源限流器，直接校验状态与时间窗后返回；
     * 2. L1 未命中后先过 Redis BitMap 布隆过滤器：若判定一定不存在（返回 {@code false}），立刻抛出 404，
     *    0 次进入 Singleflight / L2 Redis / 分布式锁 / 回源限流器 / MySQL，拦截随机不存在短码引起的缓存穿透；
     * 3. 布隆过滤器放行后按 {@code shortCode} 进入单机 Singleflight 合并同机并发回源，仅由领跑线程执行后续链路；
     * 4. 领跑线程先查 L2 Redis，命中则直接回填 L1 返回（完全不触碰分布式锁与回源限流器）；若 L2 缓存开关已关闭，
     *    则在记录 L2 bypass 后直接跳过分布式锁回源 MySQL，避免竞争实例退避后反复 Double-Check 已旁路的 L2；
     * 5. L2 开启且未命中时争抢跨实例分布式锁：持锁后 Double-Check L2 再回源 MySQL 并在 {@code finally} 原子释放锁，
     *    竞争失败则有界短暂退避 + 重查 L2 + 重试抢锁，Redis 故障或重试耗尽时 fail-open 进入受限流保护的回源；
     * 6. 真正执行 MySQL 查询前通过 {@link RouteDbBacksourceLimiter} 申请并发许可，仅包裹数据库查询并在返回后立即释放，
     *    绝不让 Redis 回填或锁释放延迟占用 DB 并发许可；许可耗尽或被中断时快速抛出 503 且不污染 L1/L2 缓存。
     */
    @Override
    public RedirectTarget resolve(String shortCode) {
        RouteSnapshot snapshot = localRouteCache.get(shortCode)
                .orElseGet(() -> {
                    if (!routeBloomFilter.mightContain(shortCode)) {
                        throw new TrackingLinkNotFoundException(shortCode);
                    }
                    return routeSingleflight.execute(shortCode, () -> loadFromL2OrDatabase(shortCode));
                });

        return validateAndBuildTarget(snapshot);
    }

    private RouteSnapshot loadFromL2OrDatabase(String shortCode) {
        // 在 L1 MISS 后、访问 L2 Redis 之前采样当前失效代次，
        // 避免并发读在写失效（evict / evictAll）之后把旧快照重新回填进本机 L1。
        long generation = localRouteCache.currentInvalidationGeneration();
        Optional<RouteSnapshot> cached = redisRouteCache.get(shortCode);
        if (cached.isPresent()) {
            localRouteCache.putIfUnchanged(cached.get(), generation);
            return cached.get();
        }
        // L2 Redis 缓存已关闭时跳过跨实例分布式锁：持锁回源不会回填共享 L2，
        // 竞争实例退避后 Double-Check L2 也必然继续旁路为空，直接回源可避免白白浪费退避延迟。
        if (!redisRouteCache.isEnabled()) {
            return loadFromDatabaseAndPopulateCaches(shortCode, generation);
        }

        // L2 MISS：尝试获取跨实例原生 Redis 分布式锁，防止多实例并发回源击穿 MySQL
        RouteDistributedLock.LockAttempt initialAttempt = routeDistributedLock.tryAcquire(shortCode);
        return switch (initialAttempt.status()) {
            case ACQUIRED -> loadUnderDistributedLock(shortCode, initialAttempt.token());
            // 开关旁路、熔断打开或 Redis 故障时直接回源：Redis 已异常或熔断时继续退避空等只会白白拉高延迟，无法指望其他节点回填 L2
            case BYPASSED, CIRCUIT_OPEN, ERROR -> loadFromDatabaseAndPopulateCaches(shortCode, generation);
            case CONTENDED -> waitAndRetryUnderContention(shortCode);
        };
    }

    /**
     * 持锁回源路径：进锁后必须先 Double-Check L2 Redis，避免前一位持锁实例刚刚回填后本实例重复查库；
     * 无论正常返回还是 404/异常退出，都在 {@code finally} 中通过 Lua 脚本原子校验 token 释放锁。
     */
    private RouteSnapshot loadUnderDistributedLock(String shortCode, String token) {
        try {
            long lockedGeneration = localRouteCache.currentInvalidationGeneration();
            Optional<RouteSnapshot> doubleChecked = redisRouteCache.get(shortCode);
            if (doubleChecked.isPresent()) {
                localRouteCache.putIfUnchanged(doubleChecked.get(), lockedGeneration);
                return doubleChecked.get();
            }
            return loadFromDatabaseAndPopulateCaches(shortCode, lockedGeneration);
        } finally {
            routeDistributedLock.release(shortCode, token);
        }
    }

    /**
     * 锁竞争（{@link RouteDistributedLock.Status#CONTENDED}）时的有界退避与重试路径：
     * 每轮短暂退避后先 Double-Check L2 Redis（大概率已被持锁节点回填，可直接 0 查库返回），
     * 仍未命中再尝试抢锁；遇线程中断、Redis 异常或重试耗尽时均立即 fail-open 回源，绝不死等。
     */
    private RouteSnapshot waitAndRetryUnderContention(String shortCode) {
        int maxAttempts = routeDistributedLock.retryMaxAttempts();
        long waitMs = routeDistributedLock.retryWaitMs();

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                backoffSleeper.sleep(waitMs);
            } catch (InterruptedException interruptedException) {
                // 恢复中断标记并立刻退出退避直接回源，避免吞掉中断信号
                Thread.currentThread().interrupt();
                long interruptedGeneration = localRouteCache.currentInvalidationGeneration();
                return loadFromDatabaseAndPopulateCaches(shortCode, interruptedGeneration);
            }

            long retryGeneration = localRouteCache.currentInvalidationGeneration();
            Optional<RouteSnapshot> doubleChecked = redisRouteCache.get(shortCode);
            if (doubleChecked.isPresent()) {
                localRouteCache.putIfUnchanged(doubleChecked.get(), retryGeneration);
                return doubleChecked.get();
            }

            RouteDistributedLock.LockAttempt retryAttempt = routeDistributedLock.tryAcquire(shortCode);
            switch (retryAttempt.status()) {
                case ACQUIRED -> {
                    return loadUnderDistributedLock(shortCode, retryAttempt.token());
                }
                case BYPASSED, CIRCUIT_OPEN, ERROR -> {
                    // Redis 在退避期间故障、熔断打开或锁已关闭，立即降级回源而非继续空等剩余重试次数
                    return loadFromDatabaseAndPopulateCaches(shortCode, retryGeneration);
                }
                case CONTENDED -> {
                    // 仍由其他实例持锁，继续下一轮有界退避
                }
            }
        }

        // 所有重试耗尽仍未命中 L2 也未抢到锁，记录 fallback 指标并兜底查库，保障 302 可用性
        routeDistributedLock.recordFallback();
        long fallbackGeneration = localRouteCache.currentInvalidationGeneration();
        return loadFromDatabaseAndPopulateCaches(shortCode, fallbackGeneration);
    }

    private RouteSnapshot loadFromDatabaseAndPopulateCaches(String shortCode, long generation) {
        // 仅对真正的 MySQL 路由查询施加并发限流，查询返回后立即在 finally 释放许可，
        // 避免后续回填 L2 Redis 或释放分布式锁的网络延迟长期占住数据库回源名额。
        RouteSnapshot snapshot = routeDbBacksourceLimiter.execute(
                shortCode,
                () -> routeSnapshotMapper.selectByShortCode(shortCode)
        );
        if (snapshot == null || !Objects.equals(shortCode, snapshot.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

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

    /**
     * 分布式锁竞争退避等待策略（默认 {@link Thread#sleep(long)}，单测可注入零阻塞实现）。
     */
    @FunctionalInterface
    public interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
