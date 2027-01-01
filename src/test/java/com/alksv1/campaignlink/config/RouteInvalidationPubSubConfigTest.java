package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.RouteCacheInvalidationBroadcaster;
import com.alksv1.campaignlink.redirect.cache.RouteInvalidationPubSubProperties;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import static org.assertj.core.api.Assertions.assertThat;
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
        });
    }

    @Configuration
    @EnableConfigurationProperties(RouteInvalidationPubSubProperties.class)
    static class PropertiesOnlyConfig {
    }
}
