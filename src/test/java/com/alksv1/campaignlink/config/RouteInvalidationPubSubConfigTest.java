package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.RouteInvalidationPubSubProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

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

    @Configuration
    @EnableConfigurationProperties(RouteInvalidationPubSubProperties.class)
    static class PropertiesOnlyConfig {
    }
}
