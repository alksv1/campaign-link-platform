package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteInvalidationPubSubProperties;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.Subscription;
import org.springframework.data.redis.connection.SubscriptionListener;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RouteInvalidationPubSubConfigTest {

    @Test
    void bindsDefaultsOverridesAndRejectsBlankChannel() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class);

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            RouteInvalidationPubSubProperties bound = context.getBean(RouteInvalidationPubSubProperties.class);
            assertThat(bound.enabled()).isFalse();
            assertThat(bound.channel()).isEqualTo("cl:route:invalidate");
        });

        runner.withPropertyValues(
                "campaign-link.cache.invalidation-pubsub.enabled=true",
                "campaign-link.cache.invalidation-pubsub.channel=cl:custom:invalidate"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            RouteInvalidationPubSubProperties bound = context.getBean(RouteInvalidationPubSubProperties.class);
            assertThat(bound.enabled()).isTrue();
            assertThat(bound.channel()).isEqualTo("cl:custom:invalidate");
        });

        runner.withPropertyValues(
                "campaign-link.cache.invalidation-pubsub.channel=   "
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void registersListenerContainerOnlyWhenEnabledAndFailsOpenWhenRedisIsUnreachableAtStartup() {
        RedisConnectionFactory unreachableFactory = mock(RedisConnectionFactory.class);
        when(unreachableFactory.getConnection())
                .thenThrow(new RedisConnectionFailureException("Simulated Redis unreachable at boot"));
        RouteCacheInvalidationBroadcaster broadcaster = mock(RouteCacheInvalidationBroadcaster.class);

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(RedirectConfig.class)
                .withBean(RedisConnectionFactory.class, () -> unreachableFactory)
                .withBean(RouteCacheInvalidationBroadcaster.class, () -> broadcaster);

        // Disabled by default -> listener container bean is not created
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RedisMessageListenerContainer.class);
        });

        // Enabled with unreachable Redis -> listener container is created and boots fail-open without crashing context
        runner.withPropertyValues(
                "campaign-link.cache.invalidation-pubsub.enabled=true",
                "campaign-link.cache.invalidation-pubsub.channel=cl:route:invalidate"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(RedisMessageListenerContainer.class);
            assertThat(context.getBean(RedisMessageListenerContainer.class).isListening()).isFalse();
        });
    }

    @Test
    void retriesStartupInBackgroundAndTransitionsToListeningWhenRedisRecovers() {
        AtomicInteger connectionAttempts = new AtomicInteger(0);
        AtomicBoolean subscribed = new AtomicBoolean(false);

        Subscription subscription = mock(Subscription.class);
        when(subscription.isAlive()).thenAnswer(invocation -> subscribed.get());
        doAnswer(invocation -> {
            subscribed.set(false);
            return null;
        }).when(subscription).close();
        doAnswer(invocation -> {
            subscribed.set(false);
            return null;
        }).when(subscription).unsubscribe();

        RedisConnection healthyConnection = mock(RedisConnection.class);
        when(healthyConnection.isSubscribed()).thenAnswer(invocation -> subscribed.get());
        when(healthyConnection.getSubscription()).thenAnswer(invocation -> subscribed.get() ? subscription : null);
        doAnswer(invocation -> {
            subscribed.set(true);
            MessageListener listener = invocation.getArgument(0);
            if (listener instanceof SubscriptionListener subscriptionListener) {
                Object[] args = invocation.getArguments();
                for (int i = 1; i < args.length; i++) {
                    if (args[i] instanceof byte[] channel) {
                        subscriptionListener.onChannelSubscribed(channel, 1L);
                    } else if (args[i] instanceof byte[][] channels) {
                        for (byte[] channel : channels) {
                            subscriptionListener.onChannelSubscribed(channel, 1L);
                        }
                    }
                }
            }
            return null;
        }).when(healthyConnection).subscribe(any(MessageListener.class), any(byte[].class));

        // Fail initial boot attempt and first retry attempt, then succeed on the second retry
        LettuceConnectionFactory recoveringFactory = mock(LettuceConnectionFactory.class);
        when(recoveringFactory.getConnection()).thenAnswer(invocation -> {
            if (connectionAttempts.incrementAndGet() <= 2) {
                throw new RedisConnectionFailureException("Simulated transient Redis startup outage");
            }
            return healthyConnection;
        });
        RouteCacheInvalidationBroadcaster broadcaster = mock(RouteCacheInvalidationBroadcaster.class);

        new ApplicationContextRunner()
                .withUserConfiguration(RedirectConfig.class)
                .withBean(RedisConnectionFactory.class, () -> recoveringFactory)
                .withBean(RouteCacheInvalidationBroadcaster.class, () -> broadcaster)
                .withPropertyValues(
                        "campaign-link.cache.invalidation-pubsub.enabled=true",
                        "campaign-link.cache.invalidation-pubsub.channel=cl:route:invalidate"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RedisMessageListenerContainer container = context.getBean(RedisMessageListenerContainer.class);
                    assertThat(container.isListening()).isFalse();

                    long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
                    while (!container.isListening() && System.nanoTime() < deadlineNanos) {
                        Thread.sleep(50);
                    }
                    assertThat(container.isListening()).isTrue();
                    assertThat(connectionAttempts.get()).isGreaterThanOrEqualTo(3);
                });
    }

    @Configuration
    @EnableConfigurationProperties(RouteInvalidationPubSubProperties.class)
    static class PropertiesOnlyConfig {
    }
}
