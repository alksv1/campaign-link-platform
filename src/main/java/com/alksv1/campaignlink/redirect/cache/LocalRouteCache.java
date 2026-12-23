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
 * 3. 通过可注入 {@link Ticker} 实现 0 sleep 的确定性过期单元测试，并暴露 Micrometer 命中/失效/容量指标。
 */
@Component
public class LocalRouteCache {

    public static final String REQUESTS_METRIC = "campaignlink.cache.l1.requests";
    public static final String EVICT_REQUESTS_METRIC = "campaignlink.cache.l1.evict.requests";
    public static final String SIZE_METRIC = "campaignlink.cache.l1.size";
    public static final String RESULT_TAG = "result";

    private final L1RouteCacheProperties properties;
    private final Cache<String, RouteSnapshot> cache;
    private final Counter hitCounter;
    private final Counter missCounter;
    private final Counter bypassCounter;
    private final Counter evictSuccessCounter;
    private final Counter evictBypassCounter;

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
        Gauge.builder(SIZE_METRIC, this.cache, Cache::estimatedSize)
                .description("Estimated number of entries currently stored in L1 Caffeine route cache")
                .register(meterRegistry);
    }

    /**
     * 从本机 L1 Caffeine 缓存读取路由快照；关闭时直接旁路返回空。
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
     * 回填本机 L1 Caffeine 缓存；仅在启用且短码有效时写入，404 场景不回填。
     */
    public void put(RouteSnapshot snapshot) {
        if (!properties.enabled() || snapshot == null || snapshot.shortCode() == null || snapshot.shortCode().isBlank()) {
            return;
        }
        cache.put(snapshot.shortCode(), snapshot);
    }

    /**
     * 主动失效单条短码对应的本机 L1 Caffeine 缓存。
     */
    public void evict(String shortCode) {
        if (!properties.enabled()) {
            evictBypassCounter.increment();
            return;
        }
        if (shortCode == null || shortCode.isBlank()) {
            return;
        }
        cache.invalidate(shortCode);
        evictSuccessCounter.increment();
    }

    /**
     * 批量主动失效多个短码对应的本机 L1 Caffeine 缓存（先过滤空值并去重）。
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
        cache.invalidateAll(validCodes);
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
