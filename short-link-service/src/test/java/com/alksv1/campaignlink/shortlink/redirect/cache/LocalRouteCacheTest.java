package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalRouteCacheTest {

    @Test
    void handlesFreshHitStaleHitPhysicalExpiryAndDisabledBypass() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicLong nanos = new AtomicLong(0L);
        L1RouteCacheProperties props = new L1RouteCacheProperties(true, 100, 10, true, 30, 5, 2, 16);
        LocalRouteCache cache = new LocalRouteCache(props, registry, nanos::get, max -> 2L);

        RouteSnapshot snap = snapshot("AbCd1234", "https://example.com/1");
        assertThat(cache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(cache.lookup("  ").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        long gen0 = cache.currentInvalidationGeneration("AbCd1234");
        assertThat(cache.putIfUnchanged(snap, gen0)).isTrue();
        assertThat(cache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(cache.lookup("AbCd1234").optionalSnapshot()).contains(snap);

        // Advance past logical TTL (10 + 2 = 12s), before physical TTL (40s) -> STALE_HIT
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(13));
        assertThat(cache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.STALE_HIT);

        // Evict increments stripe generation and rejects stale putIfUnchanged
        cache.evict("AbCd1234");
        assertThat(cache.currentInvalidationGeneration("AbCd1234")).isEqualTo(gen0 + 1);
        assertThat(cache.putIfUnchanged(snap, gen0)).isFalse();
        assertThat(registry.get(LocalRouteCache.BACKFILL_SKIPPED_METRIC).counter().count()).isEqualTo(1.0);

        // EvictAll handles nulls, blanks, duplicates
        cache.put(snap);
        cache.evictAll(Arrays.asList("AbCd1234", "AbCd1234", "", null));
        cache.cleanUp();
        assertThat(cache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        // Physical expiration with logicalExpireEnabled=false
        L1RouteCacheProperties physProps = new L1RouteCacheProperties(true, 100, 5, false, 30, 0, 2, 16);
        LocalRouteCache physCache = new LocalRouteCache(physProps, new SimpleMeterRegistry(), nanos::get, max -> 0L);
        physCache.put(snap);
        assertThat(physCache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(6));
        assertThat(physCache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);

        // Disabled cache bypasses reads and writes.
        L1RouteCacheProperties disabledProps = new L1RouteCacheProperties(false, 100, 10);
        LocalRouteCache disabledCache = new LocalRouteCache(disabledProps, registry);
        disabledCache.put(snap);
        assertThat(disabledCache.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.BYPASS);
        assertThat(disabledCache.putIfUnchanged(snap, 0L)).isFalse();
    }

    @Test
    void tracksSingleAndBatchInvalidationsForSingleflightEvenWithL1Disabled() {
        var cache = new LocalRouteCache(new L1RouteCacheProperties(false, 100, 10), new SimpleMeterRegistry());
        String code = "AbCd1234";
        long initial = cache.currentInvalidationGeneration(code);

        cache.evict(code);
        long afterSingle = cache.currentInvalidationGeneration(code);
        assertThat(afterSingle).isGreaterThan(initial);

        cache.evictAll(List.of(code, "EfGh5678"));
        assertThat(cache.currentInvalidationGeneration(code)).isGreaterThan(afterSingle);
        assertThat(cache.lookup(code).status()).isEqualTo(LocalRouteCache.LookupStatus.BYPASS);
    }

    @Test
    void validatesLookupResultAndPropertiesInvariants() {
        RouteSnapshot snap = snapshot("AbCd1234", "https://example.com/1");
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.FRESH_HIT, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LocalRouteCache.LookupResult(LocalRouteCache.LookupStatus.MISS, snap))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new L1RouteCacheProperties(true, 10, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static RouteSnapshot snapshot(String code, String url) {
        return new RouteSnapshot(
                code, url, ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL, null, null, "default", "MARKETING", "camp-1"
        );
    }
}
