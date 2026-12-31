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
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongUnaryOperator;

/**
 * 基于 Caffeine 的 L1 JVM 本地路由缓存组件（支持逻辑过期、随机抖动打散与陈旧条目兜底）。
 * <p>
 * 关键设计约束：
 * <ol>
 *   <li><b>有界堆内存</b>：强制使用 {@code maximumSize} 限制最大条目数（默认 10000），避免 JVM 堆内本地缓存无限增长引发 OOM；</li>
 *   <li><b>物理 TTL vs 逻辑 TTL</b>：
 *       <ul>
 *         <li>开启逻辑过期时，Caffeine 物理 {@code expireAfterWrite} 为 {@code ttlSeconds + staleTtlSeconds}（默认 330s），
 *             条目内部记录单调时钟逻辑过期时间戳 {@code logicalExpireAtNanos = ticker.read() + ttlSeconds + jitter}；</li>
 *         <li>逻辑过期前返回 {@link LookupStatus#FRESH_HIT}（0ms 直返、无任何后台任务）；</li>
 *         <li>逻辑过期后、物理过期前返回 {@link LookupStatus#STALE_HIT}，调用方立即使用现有快照返回 302，同时异步触发后台刷新；
 *             在 Redis 故障熔断或 DB 回源过载时，已缓存热链可在整个陈旧保留窗口内零等待持续提供 302 兜底；</li>
 *         <li>写入时叠加 {@code [0, logicalTtlJitterSeconds]} 秒随机抖动，打散同一时刻批量写入的热点 key 在 30s 后的集中逻辑过期波峰；</li>
 *         <li>关闭逻辑过期（{@code logicalExpireEnabled=false}）时，物理 TTL 退化为纯 {@code ttlSeconds}，绝不返回 {@link LookupStatus#STALE_HIT}；</li>
 *       </ul>
 *   </li>
 *   <li><b>写失效强硬删除不变量</b>：{@link #evict} 与 {@link #evictAll} 必须<b>硬删除</b> Caffeine 条目并在同一临界区推进单调递增的
 *       {@code invalidationGeneration}，而绝不保留为陈旧条目继续兜底：
 *       <ul>
 *         <li>短链/活动被暂停、禁用、结束或修改后，本机立刻 MISS 走回源校验，绝不从陈旧缓存继续放行已失效短链；</li>
 *         <li>所有写入（包括正常 MISS 回填与后台异步刷新回填）统一走 {@link #putIfUnchanged}，若在读/刷新期间发生过写失效，
 *             代次校验失败直接放弃写入并记录跳过指标，杜绝在途后台刷新把已失效旧快照重新复活回 L1；</li>
 *       </ul>
 *   </li>
 *   <li><b>确定性单调时钟</b>：物理过期与逻辑过期共用同一个 Caffeine {@link Ticker}（并通过差值判断避免 {@code nanoTime} 回绕问题），
 *       配合可注入的抖动提供器，实现 0 {@code Thread.sleep} 的确定性单元测试。</li>
 * </ol>
 */
@Component
public class LocalRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l1.requests";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l1.evict.requests";
    public static final String BACKFILL_SKIPPED_METRIC = "campaignlink.cache.l1.backfill.skipped";
    public static final String SIZE_METRIC = "campaignlink.cache.l1.size";
    public static final String RESULT_TAG = "result";

    private final L1RouteCacheProperties properties;
    private final Ticker ticker;
    private final LongUnaryOperator jitterSecondsProvider;
    private final Cache<String, LocalRouteEntry> cache;
    private final Object invalidationLock = new Object();
    private volatile long invalidationGeneration = 0L;
    private final Counter hitCounter;
    private final Counter staleHitCounter;
    private final Counter missCounter;
    private final Counter bypassCounter;
    private final Counter evictSuccessCounter;
    private final Counter evictBypassCounter;
    private final Counter backfillSkippedCounter;

    @Autowired
    public LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry) {
        this(properties, meterRegistry, Ticker.systemTicker(), LocalRouteCache::defaultJitterSeconds);
    }

    public LocalRouteCache(L1RouteCacheProperties properties, MeterRegistry meterRegistry, Ticker ticker) {
        this(properties, meterRegistry, ticker, LocalRouteCache::defaultJitterSeconds);
    }

    public LocalRouteCache(
            L1RouteCacheProperties properties,
            MeterRegistry meterRegistry,
            Ticker ticker,
            LongUnaryOperator jitterSecondsProvider
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.ticker = Objects.requireNonNull(ticker, "ticker must not be null");
        this.jitterSecondsProvider = Objects.requireNonNull(
                jitterSecondsProvider,
                "jitterSecondsProvider must not be null"
        );

        this.cache = Caffeine.newBuilder()
                .maximumSize(properties.maxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.physicalTtlSeconds()))
                .ticker(ticker)
                .build();

        this.hitCounter = registerRequestCounter(meterRegistry, "hit");
        this.staleHitCounter = registerRequestCounter(meterRegistry, "stale_hit");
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
     * 从本机 L1 Caffeine 缓存查询路由快照，返回区分新鲜命中（{@link LookupStatus#FRESH_HIT}）、
     * 逻辑过期陈旧命中（{@link LookupStatus#STALE_HIT}）、未命中（{@link LookupStatus#MISS}）与开关旁路（{@link LookupStatus#BYPASS}）的明确结果。
     * <p>
     * 读热路径完全无锁；逻辑过期时间使用单调时钟差值 {@code ticker.read() - logicalExpireAtNanos} 比较，不受系统挂钟回拨与 {@code long} 回绕影响。
     */
    public LookupResult lookup(String shortCode) {
        if (!properties.enabled()) {
            bypassCounter.increment();
            return LookupResult.bypass();
        }
        // 非法空白短码直接短路返回，不计入 miss，避免污染真实缓存命中率
        if (shortCode == null || shortCode.isBlank()) {
            return LookupResult.miss();
        }

        LocalRouteEntry entry = cache.getIfPresent(shortCode);
        if (entry == null) {
            missCounter.increment();
            return LookupResult.miss();
        }

        if (!properties.logicalExpireEnabled() || (ticker.read() - entry.logicalExpireAtNanos()) < 0L) {
            hitCounter.increment();
            return LookupResult.freshHit(entry.snapshot());
        }

        staleHitCounter.increment();
        return LookupResult.staleHit(entry.snapshot());
    }

    /**
     * 无锁读取当前写失效代次，供 L1 MISS 回源线程或后台异步刷新任务在读取 L2 Redis / MySQL 前采样。
     */
    public long currentInvalidationGeneration() {
        return invalidationGeneration;
    }

    /**
     * 仅在失效代次未发生变化时回填或刷新 L1 缓存（L1 唯一写入入口），防止并发回源或后台异步刷新把写失效（evict / evictAll）前的旧快照复活进本机缓存。
     *
     * @param snapshot           从 L2 或 MySQL 加载到的路由快照
     * @param expectedGeneration 访问 L2/MySQL 或触发后台刷新前通过 {@link #currentInvalidationGeneration()} 采样的代次
     * @return {@code true} 表示代次未变且已写入 L1（同时刷新逻辑过期与物理过期时间）；{@code false} 表示未启用、快照无效或中途发生过写失效已放弃回填
     */
    public boolean putIfUnchanged(RouteSnapshot snapshot, long expectedGeneration) {
        return putIfUnchanged(snapshot, expectedGeneration, null);
    }

    /**
     * 仅在失效代次未发生变化时回填或刷新 L1 缓存（支持热点短码按需覆盖更长的逻辑过期 TTL）。
     *
     * <p>当开启逻辑过期且 {@code logicalTtlSecondsOverride} 严格大于默认 {@code ttlSeconds} 时，
     * 将有效逻辑 TTL 钳制在 Caffeine 物理过期窗口（{@code ttlSeconds + staleTtlSeconds}）以内并叠加正常随机抖动，
     * 绝不超过物理过期上限；同时完整保留 {@code invalidationGeneration} 写失效强硬删除不变量。</p>
     *
     * @param snapshot                  从 L2 或 MySQL 加载到的路由快照
     * @param expectedGeneration        访问 L2/MySQL 或触发后台刷新前采样的失效代次
     * @param logicalTtlSecondsOverride 可选的热点延长逻辑 TTL（秒）；为 {@code null} 或不大于默认值时按常规逻辑 TTL 写入
     * @return {@code true} 表示代次未变且已写入 L1；{@code false} 表示未启用、快照无效或中途发生过写失效已放弃回填
     */
    public boolean putIfUnchanged(
            RouteSnapshot snapshot,
            long expectedGeneration,
            Long logicalTtlSecondsOverride
    ) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return false;
        }
        synchronized (invalidationLock) {
            if (invalidationGeneration != expectedGeneration) {
                backfillSkippedCounter.increment();
                return false;
            }
            long logicalExpireAtNanos = properties.logicalExpireEnabled()
                    ? computeLogicalExpireAtNanos(logicalTtlSecondsOverride)
                    : 0L;
            cache.put(snapshot.shortCode(), new LocalRouteEntry(snapshot, logicalExpireAtNanos));
            return true;
        }
    }

    /**
     * 主动硬删除单条短码对应的本机 L1 Caffeine 缓存，并在同一临界区内推进失效代次。
     * <p>
     * 显式写失效（如暂停/禁用短链）必须彻底硬删而非保留陈旧值，确保后续请求绝不会命中陈旧快照，同时阻断在途异步刷新回填旧值。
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
     * 批量主动硬删除多个短码对应的本机 L1 Caffeine 缓存（先过滤空值并去重），并在同一临界区内推进失效代次。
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

    private long computeLogicalExpireAtNanos(Long logicalTtlSecondsOverride) {
        long maxJitterSeconds = properties.logicalTtlJitterSeconds();
        long rawJitter = maxJitterSeconds > 0 ? jitterSecondsProvider.applyAsLong(maxJitterSeconds) : 0L;
        long clampedJitter = Math.max(0L, Math.min(rawJitter, maxJitterSeconds));

        long defaultLogicalTtl = properties.ttlSeconds();
        if (logicalTtlSecondsOverride != null && logicalTtlSecondsOverride > defaultLogicalTtl) {
            long physicalTtlSeconds = properties.physicalTtlSeconds();
            long clampedBase = Math.min(logicalTtlSecondsOverride, physicalTtlSeconds);
            long logicalTtlSeconds = Math.min(Math.addExact(clampedBase, clampedJitter), physicalTtlSeconds);
            return ticker.read() + TimeUnit.SECONDS.toNanos(logicalTtlSeconds);
        }

        long logicalTtlSeconds = Math.addExact(defaultLogicalTtl, clampedJitter);
        return ticker.read() + TimeUnit.SECONDS.toNanos(logicalTtlSeconds);
    }

    private static long defaultJitterSeconds(long maxJitterSeconds) {
        return ThreadLocalRandom.current().nextLong(maxJitterSeconds + 1);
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

    private record LocalRouteEntry(RouteSnapshot snapshot, long logicalExpireAtNanos) {
    }

    public enum LookupStatus {
        FRESH_HIT,
        STALE_HIT,
        MISS,
        BYPASS
    }

    public record LookupResult(LookupStatus status, RouteSnapshot snapshot) {

        private static final LookupResult MISS_RESULT = new LookupResult(LookupStatus.MISS, null);
        private static final LookupResult BYPASS_RESULT = new LookupResult(LookupStatus.BYPASS, null);

        public LookupResult {
            Objects.requireNonNull(status, "status must not be null");
            if ((status == LookupStatus.FRESH_HIT || status == LookupStatus.STALE_HIT) && snapshot == null) {
                throw new IllegalArgumentException("snapshot must not be null for hit lookup results");
            }
            if ((status == LookupStatus.MISS || status == LookupStatus.BYPASS) && snapshot != null) {
                throw new IllegalArgumentException("snapshot must be null for miss or bypass lookup results");
            }
        }

        public static LookupResult freshHit(RouteSnapshot snapshot) {
            return new LookupResult(LookupStatus.FRESH_HIT, snapshot);
        }

        public static LookupResult staleHit(RouteSnapshot snapshot) {
            return new LookupResult(LookupStatus.STALE_HIT, snapshot);
        }

        public static LookupResult miss() {
            return MISS_RESULT;
        }

        public static LookupResult bypass() {
            return BYPASS_RESULT;
        }

        public Optional<RouteSnapshot> optionalSnapshot() {
            return Optional.ofNullable(snapshot);
        }
    }
}
