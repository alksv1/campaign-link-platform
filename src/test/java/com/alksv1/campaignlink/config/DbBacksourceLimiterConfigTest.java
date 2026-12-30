package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.DbBacksourceLimiterProperties;
import com.alksv1.campaignlink.redirect.cache.RouteDbBacksourceLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class DbBacksourceLimiterConfigTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:db_backsource_limiter_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private DbBacksourceLimiterProperties properties;

        @Autowired
        private RouteDbBacksourceLimiter limiter;

        @Autowired
        private MeterRegistry meterRegistry;

        @Test
        void bindsDefaultDbBacksourceLimiterPropertiesAndRegistersMeters() {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.maxConcurrent()).isEqualTo(20);
            assertThat(properties.acquireTimeout()).isEqualTo(Duration.ofMillis(20));
            assertThat(properties.retryAfterSeconds()).isEqualTo(1);

            assertThat(limiter).isNotNull();
            assertThat(limiter.isEnabled()).isTrue();
            assertThat(limiter.maxConcurrent()).isEqualTo(20);
            assertThat(limiter.retryAfterSeconds()).isEqualTo(1);
            assertThat(limiter.inFlight()).isZero();
            assertThat(limiter.availablePermits()).isEqualTo(20);

            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.IN_FLIGHT_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "acquired").counter()).isNotNull();
            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "rejected").counter()).isNotNull();
            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "interrupted").counter()).isNotNull();
            assertThat(meterRegistry.find(RouteDbBacksourceLimiter.REQUESTS_METRIC)
                    .tag(RouteDbBacksourceLimiter.RESULT_TAG, "bypass").counter()).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:db_backsource_limiter_override_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "CACHE_DB_BACKSOURCE_LIMITER_ENABLED=false",
            "CACHE_DB_BACKSOURCE_LIMITER_MAX_CONCURRENT=8",
            "CACHE_DB_BACKSOURCE_LIMITER_ACQUIRE_TIMEOUT=0ms",
            "CACHE_DB_BACKSOURCE_LIMITER_RETRY_AFTER_SECONDS=3"
    })
    class EnvOverridesBinding {

        @Autowired
        private DbBacksourceLimiterProperties properties;

        @Autowired
        private RouteDbBacksourceLimiter limiter;

        @Test
        void bindsOverridesFromEnvironmentPlaceholders() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.maxConcurrent()).isEqualTo(8);
            assertThat(properties.acquireTimeout()).isEqualTo(Duration.ZERO);
            assertThat(properties.retryAfterSeconds()).isEqualTo(3);

            assertThat(limiter.isEnabled()).isFalse();
            assertThat(limiter.maxConcurrent()).isEqualTo(8);
            assertThat(limiter.retryAfterSeconds()).isEqualTo(3);
            assertThat(limiter.availablePermits()).isEqualTo(8);
        }
    }

    @Test
    void rejectsOutOfBoundsPropertiesDuringSpringConfigurationBinding() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class);

        runner.withPropertyValues(
                "campaign-link.cache.db-backsource-limiter.max-concurrent=0"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.db-backsource-limiter.acquire-timeout=-1ms"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.db-backsource-limiter.retry-after-seconds=0"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.db-backsource-limiter.enabled=true",
                "campaign-link.cache.db-backsource-limiter.max-concurrent=1",
                "campaign-link.cache.db-backsource-limiter.acquire-timeout=0ms",
                "campaign-link.cache.db-backsource-limiter.retry-after-seconds=1"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            DbBacksourceLimiterProperties bound = context.getBean(DbBacksourceLimiterProperties.class);
            assertThat(bound.enabled()).isTrue();
            assertThat(bound.maxConcurrent()).isEqualTo(1);
            assertThat(bound.acquireTimeout()).isEqualTo(Duration.ZERO);
            assertThat(bound.retryAfterSeconds()).isEqualTo(1);
        });
    }

    @Configuration
    @EnableConfigurationProperties(DbBacksourceLimiterProperties.class)
    static class PropertiesOnlyConfig {
    }
}
