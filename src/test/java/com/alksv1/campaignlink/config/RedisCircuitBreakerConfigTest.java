package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreaker;
import com.alksv1.campaignlink.redirect.cache.RedisCircuitBreakerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class RedisCircuitBreakerConfigTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:redis_cb_default_config_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private RedisCircuitBreakerProperties properties;

        @Autowired
        private RedisCircuitBreaker redisCircuitBreaker;

        @Autowired
        private MeterRegistry meterRegistry;

        @Autowired
        private Environment environment;

        @Test
        void bindsDefaultRedisTimeoutsAndCircuitBreakerPropertiesAndRegistersMeters() {
            assertThat(environment.getProperty("spring.data.redis.timeout", Duration.class))
                    .isEqualTo(Duration.ofMillis(100));
            assertThat(environment.getProperty("spring.data.redis.connect-timeout", Duration.class))
                    .isEqualTo(Duration.ofMillis(500));
            assertThat(environment.getProperty("spring.data.redis.lettuce.shutdown-timeout", Duration.class))
                    .isEqualTo(Duration.ofMillis(100));

            assertThat(properties.enabled()).isTrue();
            assertThat(properties.failureThreshold()).isEqualTo(5);
            assertThat(properties.openDuration()).isEqualTo(Duration.ofSeconds(10));
            assertThat(properties.halfOpenMaxProbes()).isEqualTo(2);

            assertThat(redisCircuitBreaker).isNotNull();
            assertThat(redisCircuitBreaker.isEnabled()).isTrue();
            assertThat(redisCircuitBreaker.state()).isEqualTo(RedisCircuitBreaker.State.CLOSED);

            assertThat(meterRegistry.find(RedisCircuitBreaker.STATE_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.STATE_METRIC).gauge().value()).isZero();
            assertThat(meterRegistry.find(RedisCircuitBreaker.CALLS_METRIC)
                    .tag(RedisCircuitBreaker.OUTCOME_TAG, "permitted").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.CALLS_METRIC)
                    .tag(RedisCircuitBreaker.OUTCOME_TAG, "probe_permitted").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.CALLS_METRIC)
                    .tag(RedisCircuitBreaker.OUTCOME_TAG, "short_circuited").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.CALLS_METRIC)
                    .tag(RedisCircuitBreaker.OUTCOME_TAG, "bypass").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.TRANSITIONS_METRIC)
                    .tag(RedisCircuitBreaker.FROM_TAG, "closed")
                    .tag(RedisCircuitBreaker.TO_TAG, "open").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.TRANSITIONS_METRIC)
                    .tag(RedisCircuitBreaker.FROM_TAG, "open")
                    .tag(RedisCircuitBreaker.TO_TAG, "half_open").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.TRANSITIONS_METRIC)
                    .tag(RedisCircuitBreaker.FROM_TAG, "half_open")
                    .tag(RedisCircuitBreaker.TO_TAG, "closed").counter()).isNotNull();
            assertThat(meterRegistry.find(RedisCircuitBreaker.TRANSITIONS_METRIC)
                    .tag(RedisCircuitBreaker.FROM_TAG, "half_open")
                    .tag(RedisCircuitBreaker.TO_TAG, "open").counter()).isNotNull();
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:redis_cb_override_config_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "REDIS_COMMAND_TIMEOUT=50ms",
            "REDIS_CONNECT_TIMEOUT=250ms",
            "CACHE_REDIS_CB_ENABLED=false",
            "CACHE_REDIS_CB_FAILURE_THRESHOLD=3",
            "CACHE_REDIS_CB_OPEN_DURATION=5s",
            "CACHE_REDIS_CB_HALF_OPEN_PROBES=4"
    })
    class EnvOverridesBinding {

        @Autowired
        private RedisCircuitBreakerProperties properties;

        @Autowired
        private RedisCircuitBreaker redisCircuitBreaker;

        @Autowired
        private Environment environment;

        @Test
        void bindsOverridesFromEnvironmentPlaceholders() {
            assertThat(environment.getProperty("spring.data.redis.timeout", Duration.class))
                    .isEqualTo(Duration.ofMillis(50));
            assertThat(environment.getProperty("spring.data.redis.connect-timeout", Duration.class))
                    .isEqualTo(Duration.ofMillis(250));

            assertThat(properties.enabled()).isFalse();
            assertThat(properties.failureThreshold()).isEqualTo(3);
            assertThat(properties.openDuration()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.halfOpenMaxProbes()).isEqualTo(4);
            assertThat(redisCircuitBreaker.isEnabled()).isFalse();
        }
    }

    @Test
    void rejectsOutOfBoundsPropertiesDuringSpringConfigurationBinding() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class);

        runner.withPropertyValues(
                "campaign-link.cache.redis-circuit-breaker.failure-threshold=0"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.redis-circuit-breaker.open-duration=50ms"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.redis-circuit-breaker.half-open-max-probes=0"
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.redis-circuit-breaker.enabled=true",
                "campaign-link.cache.redis-circuit-breaker.failure-threshold=1",
                "campaign-link.cache.redis-circuit-breaker.open-duration=100ms",
                "campaign-link.cache.redis-circuit-breaker.half-open-max-probes=1"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            RedisCircuitBreakerProperties bound = context.getBean(RedisCircuitBreakerProperties.class);
            assertThat(bound.failureThreshold()).isEqualTo(1);
            assertThat(bound.openDuration()).isEqualTo(Duration.ofMillis(100));
            assertThat(bound.halfOpenMaxProbes()).isEqualTo(1);
        });
    }

    @Configuration
    @EnableConfigurationProperties(RedisCircuitBreakerProperties.class)
    static class PropertiesOnlyConfig {
    }
}
