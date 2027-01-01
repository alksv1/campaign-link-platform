package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import com.alksv1.campaignlink.redirect.cache.RedisRouteCache;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import com.alksv1.campaignlink.shortlink.service.ShortLinkCoreService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * 面向单测的 {@link RedirectServiceImpl} 构造与可变时钟辅助工具，避免生产类保留过多测试重载构造器。
 */
public final class RedirectServiceTestSupport {

    public static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");
    public static final LocalDateTime DEFAULT_NOW = LocalDateTime.of(2026, 6, 15, 12, 0, 0);
    public static final Clock DEFAULT_CLOCK = Clock.fixed(DEFAULT_NOW.atZone(DEFAULT_ZONE).toInstant(), DEFAULT_ZONE);

    private RedirectServiceTestSupport() {
    }

    public static Builder builder() {
        return new Builder();
    }

    public static MutableClock mutableClock(Instant initialInstant) {
        return new MutableClock(initialInstant, DEFAULT_ZONE);
    }

    public static final class Builder {
        private ShortLinkCoreService shortLinkCoreService;
        private LocalRouteCache localRouteCache;
        private RouteBloomFilter routeBloomFilter;
        private RedisRouteCache redisRouteCache;
        private RouteSingleflight routeSingleflight;
        private RouteDbBacksourceLimiter routeDbBacksourceLimiter;
        private RedisCircuitBreaker redisCircuitBreaker;
        private Executor l1RefreshExecutor = Runnable::run;
        private MeterRegistry meterRegistry = new SimpleMeterRegistry();
        private Clock clock = DEFAULT_CLOCK;

        public Builder shortLinkCoreService(ShortLinkCoreService shortLinkCoreService) {
            this.shortLinkCoreService = shortLinkCoreService;
            return this;
        }

        public Builder localRouteCache(LocalRouteCache localRouteCache) {
            this.localRouteCache = localRouteCache;
            return this;
        }

        public Builder routeBloomFilter(RouteBloomFilter routeBloomFilter) {
            this.routeBloomFilter = routeBloomFilter;
            return this;
        }

        public Builder redisRouteCache(RedisRouteCache redisRouteCache) {
            this.redisRouteCache = redisRouteCache;
            return this;
        }

        public Builder routeSingleflight(RouteSingleflight routeSingleflight) {
            this.routeSingleflight = routeSingleflight;
            return this;
        }

        public Builder routeDbBacksourceLimiter(RouteDbBacksourceLimiter routeDbBacksourceLimiter) {
            this.routeDbBacksourceLimiter = routeDbBacksourceLimiter;
            return this;
        }

        public Builder redisCircuitBreaker(RedisCircuitBreaker redisCircuitBreaker) {
            this.redisCircuitBreaker = redisCircuitBreaker;
            return this;
        }

        public Builder l1RefreshExecutor(Executor l1RefreshExecutor) {
            this.l1RefreshExecutor = l1RefreshExecutor;
            return this;
        }

        public Builder meterRegistry(MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public RedirectServiceImpl build() {
            ShortLinkCoreService coreService = shortLinkCoreService != null
                    ? shortLinkCoreService
                    : mock(ShortLinkCoreService.class);
            LocalRouteCache l1 = localRouteCache != null
                    ? localRouteCache
                    : new LocalRouteCache(new L1RouteCacheProperties(true, 100, 30, true, 300, 0, 4, 256), meterRegistry);
            RouteBloomFilter bloom = routeBloomFilter != null ? routeBloomFilter : defaultPassThroughBloom();
            RedisRouteCache l2 = redisRouteCache != null ? redisRouteCache : mock(RedisRouteCache.class);
            RouteSingleflight singleflight = routeSingleflight != null
                    ? routeSingleflight
                    : new RouteSingleflight(new SingleflightProperties(true), meterRegistry);
            RouteDbBacksourceLimiter limiter = routeDbBacksourceLimiter != null
                    ? routeDbBacksourceLimiter
                    : new RouteDbBacksourceLimiter(
                            new DbBacksourceLimiterProperties(true, 20, Duration.ofMillis(20), 1),
                            meterRegistry
                    );
            RedisCircuitBreaker breaker = redisCircuitBreaker != null
                    ? redisCircuitBreaker
                    : new RedisCircuitBreaker(
                            new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                            meterRegistry,
                            clock
                    );
            return new RedirectServiceImpl(
                    coreService,
                    l1,
                    bloom,
                    l2,
                    singleflight,
                    limiter,
                    breaker,
                    l1RefreshExecutor,
                    meterRegistry,
                    clock
            );
        }

        private static RouteBloomFilter defaultPassThroughBloom() {
            RouteBloomFilter bloom = mock(RouteBloomFilter.class);
            lenient().when(bloom.mightContain(anyString())).thenReturn(true);
            return bloom;
        }
    }

    public static final class MutableClock extends Clock {

        private final AtomicLong epochMillis;
        private final ZoneId zone;

        public MutableClock(Instant initialInstant, ZoneId zone) {
            this.epochMillis = new AtomicLong(initialInstant.toEpochMilli());
            this.zone = zone;
        }

        public void advance(Duration delta) {
            epochMillis.addAndGet(delta.toMillis());
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(instant(), zone);
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(epochMillis.get());
        }
    }
}
