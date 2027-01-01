package com.alksv1.campaignlink.shortlink.redirect.cache;

import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkPolicyStatus;
import com.alksv1.campaignlink.common.contract.shortlink.ShortLinkStatus;
import com.alksv1.campaignlink.shortlink.redirect.config.RedirectConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RouteCacheInvalidationAndPubSubTest {

    @Test
    void publishesEvictionAndHandlesRemoteVsSelfPubSubMessages() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        LocalRouteCache l1 = new LocalRouteCache(new L1RouteCacheProperties(true, 100, 30), registry);
        RedisCircuitBreaker cb = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                registry,
                Clock.systemUTC()
        );
        RouteInvalidationPubSubProperties props = new RouteInvalidationPubSubProperties(true, "sl:route:invalidate");
        RouteCacheInvalidationBroadcaster broadcaster = new RouteCacheInvalidationBroadcaster(
                redisTemplate, l1, cb, props, registry, "inst-A"
        );

        broadcaster.publish(List.of("AbCd1234", "EfGh5678", "AbCd1234"));
        verify(redisTemplate).convertAndSend(eq("sl:route:invalidate"), eq("inst-A|AbCd1234,EfGh5678"));

        // Self message ignored
        l1.put(snapshot("AbCd1234"));
        broadcaster.onMessage(msg("inst-A|AbCd1234"), null);
        assertThat(l1.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.FRESH_HIT);
        assertThat(registry.get(RouteCacheInvalidationBroadcaster.RECEIVE_METRIC)
                .tag("result", "ignored_self").counter().count()).isEqualTo(1.0);

        // Remote message evicts local L1
        broadcaster.onMessage(msg("inst-B|AbCd1234"), null);
        assertThat(l1.lookup("AbCd1234").status()).isEqualTo(LocalRouteCache.LookupStatus.MISS);
        assertThat(registry.get(RouteCacheInvalidationBroadcaster.RECEIVE_METRIC)
                .tag("result", "evicted").counter().count()).isEqualTo(1.0);

        // Malformed / empty messages ignored cleanly
        broadcaster.onMessage(null, null);
        broadcaster.onMessage(msg("malformed-no-pipe"), null);
        broadcaster.onMessage(msg("inst-B| , "), null);

        // Publish failure opens circuit breaker and skips subsequent broadcast
        doThrow(new RedisConnectionFailureException("down")).when(redisTemplate).convertAndSend(anyString(), anyString());
        broadcaster.publish(List.of("Fail0001"));
        broadcaster.publish(List.of("Fail0002"));
        broadcaster.publish(List.of("Skip0003"));
        assertThat(registry.get(RouteCacheInvalidationBroadcaster.PUBLISH_METRIC)
                .tag("result", "skipped").counter().count()).isEqualTo(1.0);
    }

    @Test
    void failOpenRedisMessageListenerContainerDoesNotFailStartupWhenRedisIsDown() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        LocalRouteCache l1 = new LocalRouteCache(new L1RouteCacheProperties(true, 100, 30), registry);
        RedisCircuitBreaker cb = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 5, Duration.ofSeconds(10), 2),
                registry,
                Clock.systemUTC()
        );
        RouteInvalidationPubSubProperties props = new RouteInvalidationPubSubProperties(true, "sl:route:invalidate");
        RouteCacheInvalidationBroadcaster broadcaster = new RouteCacheInvalidationBroadcaster(
                redisTemplate, l1, cb, props, registry
        );

        RedisConnectionFactory failingFactory = mock(RedisConnectionFactory.class);
        when(failingFactory.getConnection()).thenThrow(new RedisConnectionFailureException("redis unreachable"));

        RedirectConfig config = new RedirectConfig();
        RedisMessageListenerContainer container = config.routeInvalidationListenerContainer(failingFactory, broadcaster, props);
        container.afterPropertiesSet();
        try {
            assertThatCode(container::start).doesNotThrowAnyException();
            assertThat(container.isListening()).isFalse();
        } finally {
            container.stop();
            container.destroy();
        }
    }

    @Test
    void listenerIsolatesFailuresAcrossSingleAndBatchEvictionPaths() {
        RedisRouteCache redisCache = mock(RedisRouteCache.class);
        LocalRouteCache localCache = mock(LocalRouteCache.class);
        RouteCacheInvalidationBroadcaster broadcaster = mock(RouteCacheInvalidationBroadcaster.class);
        RouteCacheInvalidationListener listener = new RouteCacheInvalidationListener(redisCache, localCache, broadcaster);

        // Null & empty ignored
        listener.onRouteCacheInvalidation(null);
        listener.onRouteCacheInvalidation(com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent.batch(List.of(), "empty"));
        listener.onRouteCacheInvalidation(com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent.single(" ", "blank"));

        // Single eviction errors isolated across all 3 steps
        doThrow(new RuntimeException("l2")).when(redisCache).evict("Code0001");
        doThrow(new RuntimeException("l1")).when(localCache).evict("Code0001");
        doThrow(new RuntimeException("pubsub")).when(broadcaster).publish(List.of("Code0001"));
        assertThatCode(() -> listener.onRouteCacheInvalidation(
                com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent.single("Code0001", "update")
        )).doesNotThrowAnyException();

        // Batch eviction errors isolated across all 3 steps
        List<String> batch = List.of("Code0001", "Code0002");
        doThrow(new RuntimeException("l2b")).when(redisCache).evictAll(batch);
        doThrow(new RuntimeException("l1b")).when(localCache).evictAll(batch);
        doThrow(new RuntimeException("pubsubb")).when(broadcaster).publish(batch);
        assertThatCode(() -> listener.onRouteCacheInvalidation(
                com.alksv1.campaignlink.shortlink.event.RouteCacheInvalidationEvent.batch(batch, "policy_sync")
        )).doesNotThrowAnyException();
    }

    private static DefaultMessage msg(String text) {
        return new DefaultMessage("sl:route:invalidate".getBytes(StandardCharsets.UTF_8), text.getBytes(StandardCharsets.UTF_8));
    }

    private static RouteSnapshot snapshot(String code) {
        return new RouteSnapshot(
                code, "https://example.com/" + code, ShortLinkStatus.ACTIVE, ShortLinkPolicyStatus.NORMAL,
                null, null, "default", "MARKETING", "camp-1"
        );
    }
}
