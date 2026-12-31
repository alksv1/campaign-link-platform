package com.alksv1.campaignlink.redirect.service.impl;

import com.alksv1.campaignlink.hotkey.config.HotkeyProperties;
import com.alksv1.campaignlink.hotkey.service.HotkeyDetector;
import com.alksv1.campaignlink.hotkey.service.HotkeyPromotionManager;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.redirect.dto.RedirectTarget;
import com.alksv1.campaignlink.redirect.exception.RedirectUnavailableException;
import com.alksv1.campaignlink.redirect.exception.RouteBacksourceOverloadedException;
import com.alksv1.campaignlink.redirect.mapper.RouteSnapshotMapper;
import com.alksv1.campaignlink.redirect.service.RedirectService;
import com.alksv1.campaignlink.risk.exception.CampaignBlockedException;
import com.alksv1.campaignlink.risk.model.BanState;
import com.alksv1.campaignlink.risk.service.CampaignBanRegistry;
import com.alksv1.campaignlink.trackinglink.exception.TrackingLinkNotFoundException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final RouteDistributedLock routeDistributedLock;
    private final RouteDbBacksourceLimiter routeDbBacksourceLimiter;
    private final RedisCircuitBreaker redisCircuitBreaker;
    private final Executor l1RefreshExecutor;
    private final HotkeyDetector hotkeyDetector;
    private final HotkeyPromotionManager hotkeyPromotionManager;
    private final HotkeyProperties hotkeyProperties;
    private final CampaignBanRegistry campaignBanRegistry;
    private final Clock clock;
    private final BackoffSleeper backoffSleeper;

    private final Set<String> refreshInFlight = ConcurrentHashMap.newKeySet();
    private final Counter refreshSuccessCounter;
    private final Counter refreshDiscardedCounter;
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
            RouteDistributedLock routeDistributedLock,
            RouteDbBacksourceLimiter routeDbBacksourceLimiter,
            RedisCircuitBreaker redisCircuitBreaker,
            @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN) Executor l1RefreshExecutor,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager,
            HotkeyProperties hotkeyProperties,
            CampaignBanRegistry campaignBanRegistry,
            MeterRegistry meterRegistry,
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
                redisCircuitBreaker,
                l1RefreshExecutor,
                hotkeyDetector,
                hotkeyPromotionManager,
                hotkeyProperties,
                campaignBanRegistry,
                meterRegistry,
                clock,
                Thread::sleep,
                true,
                true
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
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager,
            HotkeyProperties hotkeyProperties,
            MeterRegistry meterRegistry,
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
                redisCircuitBreaker,
                l1RefreshExecutor,
                hotkeyDetector,
                hotkeyPromotionManager,
                hotkeyProperties,
                null,
                meterRegistry,
                clock,
                Thread::sleep,
                true,
                false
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
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            MeterRegistry meterRegistry,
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
                redisCircuitBreaker,
                l1RefreshExecutor,
                null,
                null,
                HotkeyProperties.defaults(),
                null,
                meterRegistry,
                clock,
                Thread::sleep,
                false,
                false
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
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            MeterRegistry meterRegistry,
            Clock clock,
            BackoffSleeper backoffSleeper
    ) {
        this(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                null,
                null,
                HotkeyProperties.defaults(),
                null,
                meterRegistry,
                clock,
                backoffSleeper,
                false,
                false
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
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager,
            HotkeyProperties hotkeyProperties,
            MeterRegistry meterRegistry,
            Clock clock,
            BackoffSleeper backoffSleeper
    ) {
        this(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                hotkeyDetector,
                hotkeyPromotionManager,
                hotkeyProperties,
                null,
                meterRegistry,
                clock,
                backoffSleeper,
                true,
                false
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
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager,
            HotkeyProperties hotkeyProperties,
            CampaignBanRegistry campaignBanRegistry,
            MeterRegistry meterRegistry,
            Clock clock,
            BackoffSleeper backoffSleeper
    ) {
        this(
                routeSnapshotMapper,
                localRouteCache,
                routeBloomFilter,
                redisRouteCache,
                routeSingleflight,
                routeDistributedLock,
                routeDbBacksourceLimiter,
                redisCircuitBreaker,
                l1RefreshExecutor,
                hotkeyDetector,
                hotkeyPromotionManager,
                hotkeyProperties,
                campaignBanRegistry,
                meterRegistry,
                clock,
                backoffSleeper,
                true,
                true
        );
    }

    private RedirectServiceImpl(
            RouteSnapshotMapper routeSnapshotMapper,
            LocalRouteCache localRouteCache,
            RouteBloomFilter routeBloomFilter,
            RedisRouteCache redisRouteCache,
            RouteSingleflight routeSingleflight,
            RouteDistributedLock routeDistributedLock,
            RouteDbBacksourceLimiter routeDbBacksourceLimiter,
            RedisCircuitBreaker redisCircuitBreaker,
            Executor l1RefreshExecutor,
            HotkeyDetector hotkeyDetector,
            HotkeyPromotionManager hotkeyPromotionManager,
            HotkeyProperties hotkeyProperties,
            CampaignBanRegistry campaignBanRegistry,
            MeterRegistry meterRegistry,
            Clock clock,
            BackoffSleeper backoffSleeper,
            boolean requireHotkeyComponents,
            boolean requireBanRegistry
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
        this.redisCircuitBreaker = Objects.requireNonNull(redisCircuitBreaker, "redisCircuitBreaker must not be null");
        this.l1RefreshExecutor = Objects.requireNonNull(l1RefreshExecutor, "l1RefreshExecutor must not be null");
        this.hotkeyDetector = requireHotkeyComponents
                ? Objects.requireNonNull(hotkeyDetector, "hotkeyDetector must not be null")
                : hotkeyDetector;
        this.hotkeyPromotionManager = requireHotkeyComponents
                ? Objects.requireNonNull(hotkeyPromotionManager, "hotkeyPromotionManager must not be null")
                : hotkeyPromotionManager;
        this.hotkeyProperties = Objects.requireNonNull(hotkeyProperties, "hotkeyProperties must not be null");
        this.campaignBanRegistry = requireBanRegistry
                ? Objects.requireNonNull(campaignBanRegistry, "campaignBanRegistry must not be null")
                : campaignBanRegistry;
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.backoffSleeper = Objects.requireNonNull(backoffSleeper, "backoffSleeper must not be null");

        this.refreshSuccessCounter = registerRefreshCounter(meterRegistry, "success");
        this.refreshDiscardedCounter = registerRefreshCounter(meterRegistry, "discarded");
        this.refreshEvictedCounter = registerRefreshCounter(meterRegistry, "evicted");
        this.refreshCoalescedCounter = registerRefreshCounter(meterRegistry, "coalesced");
        this.refreshSkippedCircuitOpenCounter = registerRefreshCounter(meterRegistry, "skipped_circuit_open");
        this.refreshRejectedQueueFullCounter = registerRefreshCounter(meterRegistry, "rejected_queue_full");
        this.refreshFailedCounter = registerRefreshCounter(meterRegistry, "failed");
    }

    /**
     * 按 L1 Caffeine（含逻辑过期与陈旧兜底）-> Redis BitMap 布隆过滤器 -> 单机 Singleflight 合并 -> L2 Redis
     * -> 跨实例 Redis 分布式锁（含 Double-Check）-> MySQL 回源并发限流 -> MySQL 链路解析路由快照，并逐级回填缓存：
     * 1. L1 新鲜命中（{@link LocalRouteCache.LookupStatus#FRESH_HIT}）：零锁、0 次查 Redis、0 次查 MySQL，直接校验状态与时间窗返回；
     * 2. L1 逻辑过期陈旧命中（{@link LocalRouteCache.LookupStatus#STALE_HIT}）：非阻塞触发单 key 去重后台异步刷新，
     *    当前请求立即以现有快照校验状态与时间窗后 0ms 返回（不等待后台刷新，不因刷新队列满/熔断/DB 过载失败）；
     * 3. L1 未命中或旁路后先过 Redis BitMap 布隆过滤器：若判定一定不存在（返回 {@code false}），立刻抛出 404，
     *    0 次进入 Singleflight / L2 Redis / 分布式锁 / 回源限流器 / MySQL，拦截随机不存在短码引起的缓存穿透；
     * 4. 布隆过滤器放行后按 {@code shortCode} 进入单机 Singleflight 合并同机并发回源，仅由领跑线程执行后续链路；
     * 5. 领跑线程先查 L2 Redis，命中则直接回填 L1 返回；若 L2 关闭则跳过分布式锁直接回源 MySQL；
     * 6. L2 开启且未命中时争抢跨实例分布式锁：持锁后 Double-Check L2 再回源 MySQL 并在 {@code finally} 原子释放锁，
     *    竞争失败则有界短暂退避 + 重查 L2 + 重试抢锁，Redis 故障或重试耗尽时 fail-open 进入受限流保护的回源；
     * 7. 真正执行 MySQL 查询前通过 {@link RouteDbBacksourceLimiter} 申请并发许可，仅包裹数据库查询并在返回后立即释放；
     *    许可耗尽或被中断时快速抛出 503 且不污染 L1/L2 缓存。
     */
    @Override
    public RedirectTarget resolve(String shortCode) {
        LocalRouteCache.LookupResult lookupResult = localRouteCache.lookup(shortCode);
        RouteSnapshot snapshot = switch (lookupResult.status()) {
            case FRESH_HIT -> {
                enforceNotBlockedOnL1Hit(lookupResult.snapshot());
                yield lookupResult.snapshot();
            }
            case STALE_HIT -> {
                enforceNotBlockedOnL1Hit(lookupResult.snapshot());
                triggerAsyncRefresh(shortCode);
                yield lookupResult.snapshot();
            }
            case MISS, BYPASS -> {
                enforceNotBlockedOnL1Miss(shortCode);
                if (!routeBloomFilter.mightContain(shortCode)) {
                    throw new TrackingLinkNotFoundException(shortCode);
                }
                yield routeSingleflight.execute(shortCode, () -> loadFromL2OrDatabase(shortCode, null).snapshot());
            }
        };

        RedirectTarget target = validateAndBuildTarget(snapshot);
        if (hotkeyDetector != null && shortCode != null && !shortCode.isBlank()) {
            hotkeyDetector.recordAccess(shortCode);
        }
        return target;
    }

    /**
     * 非阻塞触发单 key 去重的 L1 后台异步刷新，任何情况下绝不向跳转主链路抛异常。
     * <p>
     * 1. 若 {@link RedisCircuitBreaker#isOpen()} 为真（仍处于熔断短路冷却窗口内），直接跳过刷新，避免 Redis 故障期后台任务打穿 MySQL；
     * 2. 通过 {@code refreshInFlight} 按 {@code shortCode} 原子去重，确保同一热点短码过期波峰最多只有 1 个在途刷新任务；
     * 3. 提交前采样 {@code invalidationGeneration}，确保若任务排队或执行期间发生写失效（{@code evict}/{@code evictAll}），
     *    后台刷新绝不会把旧快照重新复活回 L1；
     * 4. 有界刷新队列满触发 {@link RejectedExecutionException} 时立刻清理在途标记并保留 L1 陈旧条目继续兜底。
     */
    private void triggerAsyncRefresh(String shortCode) {
        if (redisCircuitBreaker.isOpen()) {
            refreshSkippedCircuitOpenCounter.increment();
            return;
        }
        if (!refreshInFlight.add(shortCode)) {
            refreshCoalescedCounter.increment();
            return;
        }
        long expectedGeneration = localRouteCache.currentInvalidationGeneration();
        try {
            l1RefreshExecutor.execute(() -> refreshRouteInBackground(shortCode, expectedGeneration));
        } catch (RejectedExecutionException rejectedException) {
            refreshInFlight.remove(shortCode);
            refreshRejectedQueueFullCounter.increment();
            log.warn("L1 路由缓存后台异步刷新队列已满，已跳过本次刷新并保留现有陈旧条目: shortCode={}", shortCode);
        } catch (RuntimeException exception) {
            refreshInFlight.remove(shortCode);
            refreshFailedCounter.increment();
            log.warn("提交 L1 路由缓存后台异步刷新任务失败，已保留现有陈旧条目: shortCode={}", shortCode, exception);
        }
    }

    /**
     * 后台异步刷新执行体：仅更新路由缓存（不记录任何点击事件），始终在 {@code finally} 清理 {@code refreshInFlight}。
     */
    private void refreshRouteInBackground(String shortCode, long expectedGeneration) {
        try {
            // 排队等待期间若 Redis 熔断器打开，启动前再次快速短路保护 MySQL
            if (redisCircuitBreaker.isOpen()) {
                refreshSkippedCircuitOpenCounter.increment();
                return;
            }
            // 已命中过 L1 的已知短码直接走 Singleflight -> L2 -> 分布式锁 -> DB 限流 -> MySQL（跳过布隆过滤额外 RTT）；
            // 内部统一通过 putIfUnchanged(..., expectedGeneration) 回填 L1，写失效发生时自动放弃回填并记为 discarded。
            AtomicBoolean loaderExecuted = new AtomicBoolean(false);
            AtomicBoolean l1Written = new AtomicBoolean(false);
            routeSingleflight.execute(shortCode, () -> {
                RouteLoadResult loadResult = loadFromL2OrDatabase(shortCode, expectedGeneration);
                loaderExecuted.set(true);
                l1Written.set(loadResult.l1Written());
                return loadResult.snapshot();
            });
            boolean written = loaderExecuted.get()
                    ? l1Written.get()
                    : localRouteCache.currentInvalidationGeneration() == expectedGeneration;
            if (written) {
                refreshSuccessCounter.increment();
            } else {
                refreshDiscardedCounter.increment();
            }
        } catch (TrackingLinkNotFoundException notFoundException) {
            // 后台确认路由在 L2 与 MySQL 中均已不存在，硬删除 L1 中的幽灵陈旧条目
            localRouteCache.evict(shortCode);
            refreshEvictedCounter.increment();
        } catch (RouteBacksourceOverloadedException overloadedException) {
            // DB 回源过载时保留 L1 现有陈旧条目继续兜底，绝不删除
            refreshFailedCounter.increment();
            log.warn(
                    "L1 路由缓存后台异步刷新遇 MySQL 回源过载，保留现有陈旧条目继续兜底: shortCode={}, retryAfterSeconds={}",
                    shortCode,
                    overloadedException.getRetryAfterSeconds()
            );
        } catch (RuntimeException exception) {
            // 任意运行时异常均保留 L1 现有陈旧条目，保障热链持续可用
            refreshFailedCounter.increment();
            log.warn("L1 路由缓存后台异步刷新失败，保留现有陈旧条目继续兜底: shortCode={}", shortCode, exception);
        } finally {
            refreshInFlight.remove(shortCode);
        }
    }

    private RouteLoadResult loadFromL2OrDatabase(String shortCode, Long fixedGeneration) {
        // 在 L1 MISS 后、访问 L2 Redis 之前采样当前失效代次（后台刷新复用触发前采样的代次），
        // 避免并发读或后台刷新在写失效（evict / evictAll）之后把旧快照重新回填进本机 L1。
        long generation = resolveGeneration(fixedGeneration);
        Optional<RouteSnapshot> cached = redisRouteCache.get(shortCode);
        if (cached.isPresent()) {
            RouteLoadResult l2Result = handleL2CacheHit(cached.get(), generation);
            if (l2Result != null) {
                return l2Result;
            }
        }
        // L2 Redis 缓存已关闭时跳过跨实例分布式锁：持锁回源不会回填共享 L2，
        // 竞争实例退避后 Double-Check L2 也必然继续旁路为空，直接回源可避免白白浪费退避延迟。
        if (!redisRouteCache.isEnabled()) {
            return loadFromDatabaseAndPopulateCaches(shortCode, generation, false);
        }

        // L2 MISS：尝试获取跨实例原生 Redis 分布式锁，防止多实例并发回源击穿 MySQL
        RouteDistributedLock.LockAttempt initialAttempt = routeDistributedLock.tryAcquire(shortCode);
        return switch (initialAttempt.status()) {
            case ACQUIRED -> loadUnderDistributedLock(shortCode, initialAttempt.token(), fixedGeneration);
            // 开关旁路、熔断打开或 Redis 故障时直接回源：Redis 已异常或熔断时继续退避空等只会白白拉高延迟，无法指望其他节点回填 L2
            case BYPASSED, CIRCUIT_OPEN, ERROR -> loadFromDatabaseAndPopulateCaches(shortCode, generation, true);
            case CONTENDED -> waitAndRetryUnderContention(shortCode, fixedGeneration);
        };
    }

    /**
     * 持锁回源路径：进锁后必须先 Double-Check L2 Redis，避免前一位持锁实例刚刚回填后本实例重复查库；
     * 无论正常返回还是 404/异常退出，都在 {@code finally} 中通过 Lua 脚本原子校验 token 释放锁。
     */
    private RouteLoadResult loadUnderDistributedLock(String shortCode, String token, Long fixedGeneration) {
        try {
            long lockedGeneration = resolveGeneration(fixedGeneration);
            Optional<RouteSnapshot> doubleChecked = redisRouteCache.get(shortCode);
            if (doubleChecked.isPresent()) {
                RouteLoadResult l2Result = handleL2CacheHit(doubleChecked.get(), lockedGeneration);
                if (l2Result != null) {
                    return l2Result;
                }
            }
            return loadFromDatabaseAndPopulateCaches(shortCode, lockedGeneration, true);
        } finally {
            routeDistributedLock.release(shortCode, token);
        }
    }

    /**
     * 锁竞争（{@link RouteDistributedLock.Status#CONTENDED}）时的有界退避与重试路径：
     * 每轮短暂退避后先 Double-Check L2 Redis（大概率已被持锁节点回填，可直接 0 查库返回），
     * 仍未命中再尝试抢锁；遇线程中断、Redis 异常或重试耗尽时均立即 fail-open 回源，绝不死等。
     */
    private RouteLoadResult waitAndRetryUnderContention(String shortCode, Long fixedGeneration) {
        int maxAttempts = routeDistributedLock.retryMaxAttempts();
        long waitMs = routeDistributedLock.retryWaitMs();

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                backoffSleeper.sleep(waitMs);
            } catch (InterruptedException interruptedException) {
                // 恢复中断标记并立刻退出退避直接回源，避免吞掉中断信号
                Thread.currentThread().interrupt();
                long interruptedGeneration = resolveGeneration(fixedGeneration);
                return loadFromDatabaseAndPopulateCaches(shortCode, interruptedGeneration, true);
            }

            long retryGeneration = resolveGeneration(fixedGeneration);
            Optional<RouteSnapshot> doubleChecked = redisRouteCache.get(shortCode);
            if (doubleChecked.isPresent()) {
                RouteLoadResult l2Result = handleL2CacheHit(doubleChecked.get(), retryGeneration);
                if (l2Result != null) {
                    return l2Result;
                }
            }

            RouteDistributedLock.LockAttempt retryAttempt = routeDistributedLock.tryAcquire(shortCode);
            switch (retryAttempt.status()) {
                case ACQUIRED -> {
                    return loadUnderDistributedLock(shortCode, retryAttempt.token(), fixedGeneration);
                }
                case BYPASSED, CIRCUIT_OPEN, ERROR -> {
                    // Redis 在退避期间故障、熔断打开或锁已关闭，立即降级回源而非继续空等剩余重试次数
                    return loadFromDatabaseAndPopulateCaches(shortCode, retryGeneration, true);
                }
                case CONTENDED -> {
                    // 仍由其他实例持锁，继续下一轮有界退避
                }
            }
        }

        // 所有重试耗尽仍未命中 L2 也未抢到锁，记录 fallback 指标并兜底查库，保障 302 可用性
        routeDistributedLock.recordFallback();
        long fallbackGeneration = resolveGeneration(fixedGeneration);
        return loadFromDatabaseAndPopulateCaches(shortCode, fallbackGeneration, true);
    }

    private RouteLoadResult handleL2CacheHit(RouteSnapshot snapshot, long generation) {
        if (campaignBanRegistry != null && snapshot.campaignId() != null) {
            campaignBanRegistry.refreshFromRedis(snapshot.campaignId());
            campaignBanRegistry.observeSnapshot(
                    snapshot.campaignId(),
                    snapshot.campaignStatus(),
                    snapshot.banVersion()
            );
        }
        if (isBlockedSnapshot(snapshot)) {
            if (campaignBanRegistry != null && snapshot.campaignId() != null) {
                campaignBanRegistry.registerBlockedShortCodes(snapshot.campaignId(), List.of(snapshot.shortCode()));
            }
            if (!STATUS_BLOCKED.equals(snapshot.campaignStatus()) || isStaleBanVersionSnapshot(snapshot)) {
                redisRouteCache.evict(snapshot.shortCode());
            }
            evictBlockedArtifacts(snapshot.shortCode());
            return new RouteLoadResult(snapshot, false);
        }
        if (isStaleBanVersionSnapshot(snapshot)) {
            redisRouteCache.evict(snapshot.shortCode());
            return null;
        }
        boolean l1Written = writeToLocalRouteCache(snapshot, generation);
        return new RouteLoadResult(snapshot, l1Written);
    }

    private RouteLoadResult loadFromDatabaseAndPopulateCaches(String shortCode, long generation, boolean l2Enabled) {
        // 在真正访问 MySQL 前采样共享 L2 失效版本号（仅在 L2 开启的回源路径执行，L1/L2 命中热路径零额外 Redis RTT），
        // 供后续 Lua 条件回填检测回源期间是否发生本机或跨实例写失效（evict / evictAll）。
        OptionalLong expectedL2Version = l2Enabled
                ? redisRouteCache.currentInvalidationVersion(shortCode)
                : OptionalLong.empty();

        // 仅对真正的 MySQL 路由查询施加并发限流，查询返回后立即在 finally 释放许可，
        // 避免后续回填 L2 Redis 或释放分布式锁的网络延迟长期占住数据库回源名额。
        RouteSnapshot snapshot = routeDbBacksourceLimiter.execute(
                shortCode,
                () -> routeSnapshotMapper.selectByShortCode(shortCode)
        );
        if (snapshot == null || !Objects.equals(shortCode, snapshot.shortCode())) {
            throw new TrackingLinkNotFoundException(shortCode);
        }

        if (campaignBanRegistry != null && snapshot.campaignId() != null) {
            campaignBanRegistry.observeSnapshot(
                    snapshot.campaignId(),
                    snapshot.campaignStatus(),
                    snapshot.banVersion()
            );
        }
        if (isBlockedSnapshot(snapshot)) {
            if (campaignBanRegistry != null && snapshot.campaignId() != null) {
                campaignBanRegistry.registerBlockedShortCodes(snapshot.campaignId(), List.of(shortCode));
            }
            evictBlockedArtifacts(shortCode);
            return new RouteLoadResult(snapshot, false);
        }
        if (isStaleBanVersionSnapshot(snapshot)) {
            // 在途回源或后台异步刷新携带落后于当前 banVersion 的预封禁旧快照，拒绝回填 L2/L1，杜绝复活旧路由
            return new RouteLoadResult(snapshot, false);
        }

        // L2 已关闭时直接跳过 L2 条件回填守卫，交由 L1 代次校验保护本机缓存
        if (!l2Enabled) {
            redisRouteCache.put(snapshot);
            boolean l1Written = writeToLocalRouteCache(snapshot, generation);
            return new RouteLoadResult(snapshot, l1Written);
        }

        // 单机快速守卫：在写入共享 L2 Redis 之前先校验本机失效代次；
        // 若在回源或后台异步刷新期间本机已观察到写失效（evict / evictAll），立刻跳过 L2 回填，
        // 再交由 writeToLocalRouteCache 经 L1 代次校验记录跳过指标并拒绝写入本机缓存。
        if (localRouteCache.currentInvalidationGeneration() != generation) {
            redisRouteCache.recordBackfillSkipped();
            boolean l1Written = writeToLocalRouteCache(snapshot, generation);
            return new RouteLoadResult(snapshot, l1Written);
        }

        // 先按失效版本号条件回填共享 L2 Redis，再按失效代次条件回填本机 L1 Caffeine，与写失效“先删 L2 再删 L1”的层级顺序保持一致
        if (expectedL2Version.isPresent()) {
            RedisRouteCache.PutResult l2PutResult = redisRouteCache.putIfUnchanged(
                    snapshot,
                    expectedL2Version.getAsLong()
            );
            if (l2PutResult == RedisRouteCache.PutResult.SKIPPED_STALE) {
                // 跨实例或并发写失效已推进 Redis 失效版本号，说明当前 DB 快照已被后续提交覆盖，
                // 同步放弃回填本机 L1，杜绝本节点继续缓存过期 ACTIVE 快照。
                return new RouteLoadResult(snapshot, false);
            }
        }

        boolean l1Written = writeToLocalRouteCache(snapshot, generation);
        return new RouteLoadResult(snapshot, l1Written);
    }

    private boolean writeToLocalRouteCache(RouteSnapshot snapshot, long expectedGeneration) {
        if (isBlockedSnapshot(snapshot)) {
            evictBlockedArtifacts(snapshot.shortCode());
            return false;
        }
        if (isStaleBanVersionSnapshot(snapshot)) {
            return false;
        }
        if (hotkeyPromotionManager != null && hotkeyPromotionManager.isHot(snapshot.shortCode())) {
            boolean written = localRouteCache.putIfUnchanged(
                    snapshot,
                    expectedGeneration,
                    hotkeyProperties.hotL1LogicalTtlSeconds()
            );
            if (written) {
                hotkeyPromotionManager.recordL1HotPromotion();
            }
            return written;
        }
        return localRouteCache.putIfUnchanged(snapshot, expectedGeneration);
    }

    private long resolveGeneration(Long fixedGeneration) {
        return fixedGeneration != null ? fixedGeneration : localRouteCache.currentInvalidationGeneration();
    }

    private void enforceNotBlockedOnL1Hit(RouteSnapshot snapshot) {
        if (isBlockedSnapshot(snapshot)) {
            if (campaignBanRegistry != null && snapshot.campaignId() != null) {
                campaignBanRegistry.observeSnapshot(
                        snapshot.campaignId(),
                        snapshot.campaignStatus(),
                        snapshot.banVersion()
                );
                campaignBanRegistry.registerBlockedShortCodes(snapshot.campaignId(), List.of(snapshot.shortCode()));
            }
            evictBlockedArtifacts(snapshot.shortCode());
            throw buildCampaignBlockedException(snapshot);
        }
    }

    private void enforceNotBlockedOnL1Miss(String shortCode) {
        if (campaignBanRegistry == null || shortCode == null || shortCode.isBlank()) {
            return;
        }
        Optional<BanState> blockedState = campaignBanRegistry.findBlockedStateByShortCode(shortCode);
        if (blockedState.isPresent()) {
            BanState state = blockedState.get();
            campaignBanRegistry.recordRedirectBlocked();
            throw CampaignBlockedException.forCampaign(state.campaignId(), state.banVersion(), state.reason());
        }
    }

    private boolean isBlockedSnapshot(RouteSnapshot snapshot) {
        if (snapshot == null) {
            return false;
        }
        if (campaignBanRegistry != null && snapshot.campaignId() != null) {
            return campaignBanRegistry.isBlocked(
                    snapshot.campaignId(),
                    snapshot.campaignStatus(),
                    snapshot.banVersion()
            );
        }
        return STATUS_BLOCKED.equals(snapshot.campaignStatus());
    }

    private boolean isStaleBanVersionSnapshot(RouteSnapshot snapshot) {
        return campaignBanRegistry != null
                && snapshot != null
                && snapshot.campaignId() != null
                && snapshot.banVersion() < campaignBanRegistry.currentBanVersion(snapshot.campaignId());
    }

    private void evictBlockedArtifacts(String shortCode) {
        localRouteCache.evict(shortCode);
        if (hotkeyPromotionManager != null) {
            hotkeyPromotionManager.suppressAll(List.of(shortCode));
        }
    }

    private CampaignBlockedException buildCampaignBlockedException(RouteSnapshot snapshot) {
        long campaignId = snapshot.campaignId() != null ? snapshot.campaignId() : 0L;
        long banVersion = snapshot.banVersion();
        String reason = null;
        if (campaignBanRegistry != null) {
            campaignBanRegistry.recordRedirectBlocked();
            Optional<BanState> localState = campaignBanRegistry.localState(campaignId);
            if (localState.isPresent()) {
                banVersion = Math.max(banVersion, localState.get().banVersion());
                reason = localState.get().reason();
            }
        }
        return CampaignBlockedException.forCampaign(campaignId, banVersion, reason);
    }

    private RedirectTarget validateAndBuildTarget(RouteSnapshot snapshot) {
        if (isBlockedSnapshot(snapshot)) {
            throw buildCampaignBlockedException(snapshot);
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
                .description("Number of L1 Caffeine route cache background async refresh attempts grouped by result")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private record RouteLoadResult(RouteSnapshot snapshot, boolean l1Written) {
    }

    /**
     * 分布式锁竞争退避等待策略（默认 {@link Thread#sleep(long)}，单测可注入零阻塞实现）。
     */
    @FunctionalInterface
    public interface BackoffSleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
