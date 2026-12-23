package com.alksv1.campaignlink.redirect.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 基于 Caffeine 的 L1 JVM 本地路由缓存组件。
 * <p>
 * 关键设计约束：
 * 1. 强制使用 {@code maximumSize} 限制最大条目数（默认 10000），避免 JVM 堆内本地缓存无限增长引发 OOM；
 * 2. 使用短 {@code expireAfterWrite} TTL（默认 30s，远短于 L2 Redis 的 300s），在无跨节点广播的切片阶段控制多实例短暂旧值窗口；
 * 3. 通过“单调递增的失效代次 {@code invalidationGeneration} + 条件写入 {@link #putIfUnchanged}”防止并发读回填把刚刚被
 *    {@link #evict} 或 {@link #evictAll} 清理掉的旧快照重新塞回 L1：
 *    - 读热路径 {@link #get} 与读前代次采样 {@link #currentInvalidationGeneration} 完全无锁；
 *    - 仅在真正失效与回填写入时进入轻量 {@code invalidationLock}，原子校验代次是否变化；
 *    - 仅占单个 {@code long} 的 O(1) 内存，无按 key 维护版本表带来的内存增长或清理泄漏问题，且天然同时覆盖单删与批量删；
 * 4. 通过可注入 {@link Ticker} 实现 0 sleep 的确定性过期单元测试，并暴露 Micrometer 命中/失效/回填跳过/容量指标。
 */
@Component
public class LocalRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l1.requests";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l1.evict.requests";
    public static final String BACKFILL_SKIPPED_METRIC = "campaignlink.cache.l1.backfill.skipped";
    public static final String SIZE_METRIC = "campaignlink.cache.l1.size";
    public static final String RESULT_TAG = "result";

    private final L1RouteCacheProperties properties;
    private final Cache<String, RouteSnapshot> cache;
    private final Object invalidationLock = new Object();
    private volatile long invalidationGeneration = 0L;
    private final Counter hitCounter;
    private final Counter missCounter;
    private final Counter bypassCounter;
    private final Counter evictSuccessCounter;
    private final Counter evictBypassCounter;
    private final Counter backfillSkippedCounter;

    @Autowired
    public LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry) {
        this(properties, meterRegistry, Ticker.systemTicker());
    }

    LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry, Ticker ticker) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        Objects.requireNonNull(ticker, "ticker must not be null");

        this.cache = Caffeine.newBuilder()
                .maximumSize(properties.maxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.ttlSeconds()))
                .ticker(ticker)
                .build();

        this.hitCounter = registerRequestCounter(meterRegistry, "hit");
        this.missCounter = registerRequestCounter(meterRegistry, "miss");
        this.bypassCounter = registerRequestCounter(meterRegistry, "bypass");
        this.evictSuccessCounter = registerEvictCounter(meterRegistry, "success");
        this.evictBypassCounter = registerEvictCounter(meterRegistry, "bypass");
        this.backfillSkippedCounter = Counter.builder(BACKFILL_SKIPPED_METRIC)
                .description("Number of stale L1 Caffeine route cache backfills skipped due to concurrent invalidation")
                .register(meterRegistry);
        Gauge.builder(SIZE_METRIC, this.cache, Cache::estimatedSize)
                .description("Estimated number of entries currently stored in L1 Caffeine route cache")
                .register(meterRegistry);
    }

    /**
     * 从本机 L1 Caffeine 缓存读取路由快照；热路径完全无锁，关闭时直接旁路返回空。
     */
    public Optional<RouteSnapshot> get(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return Optional.empty();
        }
        if (shortCode == null || shortCode.isBlank()) {
            missCounter.increment();
            return Optional.empty();
        }

        RouteSnapshot snapshot = cache.getIfPresent(shortCode);
        if (snapshot != null) {
            hitCounter.increment();
            return Optional.of(snapshot);
        }
        missCounter.increment();
        return Optional.empty();
    }

    /**
     * 无锁读取当前写失效代次，供 L1 MISS 线程在访问 L2 Redis 和 MySQL 前采样。
     */
    public long currentInvalidationGeneration() {
        return invalidationGeneration;
    }

    /**
     * 回填本机 L1 Caffeine 缓存；仅在启用且短码有效时写入，404 场景不回填。
     */
    public void put(RouteSnapshot snapshot) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return;
        }
        synchronized (invalidationLock) {
            cache.put(snapshot.shortCode(), snapshot);
        }
    }

    /**
     * 仅在失效代次未发生变化时回填 L1 缓存，防止 L1 MISS 读到的旧快照在写失效（evict / evictAll）后复活进本机缓存。
     *
     * @param snapshot           从 L2 或 MySQL 加载到的路由快照
     * @param expectedGeneration 访问 L2/MySQL 前通过 {@link #currentInvalidationGeneration()} 采样的代次
     * @return {@code true} 表示代次未变且已写入 L1；{@code false} 表示未启用、快照无效或中途发生过写失效已放弃回填
     */
    public boolean putIfUnchanged(RouteSnapshot snapshot, long expectedGeneration) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return false;
        }
        synchronized (invalidationLock) {
            if (invalidationGeneration != expectedGeneration) {
                backfillSkippedCounter.increment();
                return false;
            }
            cache.put(snapshot.shortCode(), snapshot);
            return true;
        }
    }

    /**
     * 主动失效单条短码对应的本机 L1 Caffeine 缓存，并在同一临界区内推进失效代次以阻断并发旧值回填。
     */
    public void evict(String shortCode) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }
        synchronized (invalidationLock) {
            invalidationGeneration++;
            cache.invalidate(shortCode);
        }
        evictSuccessCounter.increment();
    }

    /**
     * 批量主动失效多个短码对应的本机 L1 Caffeine 缓存（先过滤空值并去重），并在同一临界区内推进失效代次。
     */
    public void evictAll(Collection<String> shortCodes) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCodes == null || shortCodes.isEmpty()) {
            return;
        }
        List<String> validCodes = shortCodes.stream()
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();
        if (validCodes.isEmpty()) {
            return;
        }
        synchronized (invalidationLock) {
            invalidationGeneration++;
            cache.invalidateAll(validCodes);
        }
        evictSuccessCounter.increment();
    }

    void cleanUp() {
        cache.cleanUp();
    }

    private static Counter registerRequestCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache read attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }

    private static Counter registerEvictCounter(MeterRegistry meterRegistry, String result) {
        return Counter.builder(EVICT_REQUESTS_METRIC)
                .description("Number of L1 Caffeine route cache eviction attempts")
                .tag(RESULT_TAG, result)
                .register(meterRegistry);
    }
}
