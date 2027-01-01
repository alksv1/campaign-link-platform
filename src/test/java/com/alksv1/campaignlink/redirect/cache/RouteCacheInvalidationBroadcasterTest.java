package com.alksv1.campaignlink.redirect.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class RouteCacheInvalidationBroadcasterTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-06-15T04:00:00Z"), ZoneOffset.UTC);

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private LocalRouteCache localRouteCache;

    private SimpleMeterRegistry meterRegistry;
    private RedisCircuitBreaker circuitBreaker;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        circuitBreaker = new RedisCircuitBreaker(
                new RedisCircuitBreakerProperties(true, 2, Duration.ofSeconds(10), 1),
                meterRegistry,
                FIXED_CLOCK
        );
    }

    @Test
    void doesNothingWhenDisabled() {
        RouteInvalidationPubSubProperties props = new RouteInvalidationPubSubProperties(false, "cl:route:invalidate");
        RouteCacheInvalidationBroadcaster broadcaster = new RouteCacheInvalidationBroadcaster(
                stringRedisTemplate, localRouteCache, circuitBreaker, props, meterRegistry, "node-a"
        );

        broadcaster.publish(List.of("Code0001", "Code0002"));
        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    void publishesCompactMessageAndHandlesPeerAndSelfMessagesCleanly() {
        RouteInvalidationPubSubProperties props = new RouteInvalidationPubSubProperties(true, "cl:route:invalidate");
        RouteCacheInvalidationBroadcaster broadcaster = new RouteCacheInvalidationBroadcaster(
                stringRedisTemplate, localRouteCache, circuitBreaker, props, meterRegistry, "node-a"
        );

        broadcaster.publish(List.of("Code0001", "Code0002", "Code0001"));
        verify(stringRedisTemplate).convertAndSend("cl:route:invalidate", "node-a|Code0001,Code0002");
        assertThat(meterRegistry.get(RouteCacheInvalidationBroadcaster.PUBLISH_METRIC)
                .tag("result", "success").counter().count()).isEqualTo(1.0);

        // Self-echo is ignored
        byte[] channel = "cl:route:invalidate".getBytes(StandardCharsets.UTF_8);
        broadcaster.onMessage(
                new DefaultMessage(channel, "node-a|Code0001,Code0002".getBytes(StandardCharsets.UTF_8)),
                channel
        );
        verifyNoInteractions(localRouteCache);
        assertThat(meterRegistry.get(RouteCacheInvalidationBroadcaster.RECEIVE_METRIC)
                .tag("result", "ignored_self").counter().count()).isEqualTo(1.0);

        // Peer message evicts local L1 cache
        broadcaster.onMessage(
                new DefaultMessage(channel, "node-b|Code0001,Code0002".getBytes(StandardCharsets.UTF_8)),
                channel
        );
        verify(localRouteCache).evictAll(List.of("Code0001", "Code0002"));
        assertThat(meterRegistry.get(RouteCacheInvalidationBroadcaster.RECEIVE_METRIC)
                .tag("result", "evicted").counter().count()).isEqualTo(1.0);

        // Malformed / empty messages are ignored safely
        broadcaster.onMessage(null, channel);
        broadcaster.onMessage(new DefaultMessage(channel, "malformed".getBytes(StandardCharsets.UTF_8)), channel);
        broadcaster.onMessage(new DefaultMessage(channel, "node-b|".getBytes(StandardCharsets.UTF_8)), channel);
    }

    @Test
    void degradesFailOpenWhenPublishThrowsOrCircuitBreakerIsOpen() {
        RouteInvalidationPubSubProperties props = new RouteInvalidationPubSubProperties(true, "cl:route:invalidate");
        RouteCacheInvalidationBroadcaster broadcaster = new RouteCacheInvalidationBroadcaster(
                stringRedisTemplate, localRouteCache, circuitBreaker, props, meterRegistry, "node-a"
        );
        doThrow(new RedisConnectionFailureException("redis down"))
                .when(stringRedisTemplate).convertAndSend("cl:route:invalidate", "node-a|Fail0001");

        assertThatCode(() -> broadcaster.publish(List.of("Fail0001"))).doesNotThrowAnyException();
        assertThatCode(() -> broadcaster.publish(List.of("Fail0001"))).doesNotThrowAnyException();
        assertThat(circuitBreaker.isOpen()).isTrue();

        // Next publish short-circuits via circuit breaker
        assertThatCode(() -> broadcaster.publish(List.of("Skip0001"))).doesNotThrowAnyException();
        assertThat(meterRegistry.get(RouteCacheInvalidationBroadcaster.PUBLISH_METRIC)
                .tag("result", "failed").counter().count()).isEqualTo(2.0);
        assertThat(meterRegistry.get(RouteCacheInvalidationBroadcaster.PUBLISH_METRIC)
                .tag("result", "skipped").counter().count()).isEqualTo(1.0);
    }

    @Test
    void rejectsBlankChannelProperty() {
        assertThatThrownBy(() -> new RouteInvalidationPubSubProperties(true, "   "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
