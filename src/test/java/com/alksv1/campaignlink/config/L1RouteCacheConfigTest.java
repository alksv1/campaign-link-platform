package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import com.alksv1.campaignlink.redirect.service.impl.RedirectServiceImpl;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class L1RouteCacheConfigTest {

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:l1_cache_config_default_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false"
    })
    class DefaultBinding {

        @Autowired
        private L1RouteCacheProperties properties;

        @Autowired
        private LocalRouteCache localRouteCache;

        @Autowired
        @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN)
        private ExecutorService l1RefreshExecutor;

        @Autowired
        private MeterRegistry meterRegistry;

        @Test
        void bindsDefaultL1RouteCachePropertiesAndRegistersMetersAndBoundedRefreshExecutor() throws Exception {
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.maxSize()).isEqualTo(10_000L);
            assertThat(properties.ttlSeconds()).isEqualTo(30L);
            assertThat(properties.logicalExpireEnabled()).isTrue();
            assertThat(properties.staleTtlSeconds()).isEqualTo(300L);
            assertThat(properties.logicalTtlJitterSeconds()).isEqualTo(5L);
            assertThat(properties.refreshThreads()).isEqualTo(4);
            assertThat(properties.refreshQueueCapacity()).isEqualTo(256);
            assertThat(properties.physicalTtlSeconds()).isEqualTo(330L);

            assertThat(localRouteCache).isNotNull();
            assertThat(l1RefreshExecutor).isInstanceOf(ThreadPoolExecutor.class);
            ThreadPoolExecutor pool = (ThreadPoolExecutor) l1RefreshExecutor;
            assertThat(pool.getCorePoolSize()).isEqualTo(4);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(256);

            Future<String> workerInfo = l1RefreshExecutor.submit(
                    () -> Thread.currentThread().getName() + "|" + Thread.currentThread().isDaemon()
            );
            assertThat(workerInfo.get(5, TimeUnit.SECONDS)).matches("l1-route-refresh-\\d+\\|true");

            assertThat(meterRegistry.find(LocalRouteCache.SIZE_METRIC).gauge()).isNotNull();
            assertThat(meterRegistry.find(LocalRouteCache.REQUESTS_METRIC)
                    .tag(LocalRouteCache.RESULT_TAG, "hit").counter()).isNotNull();
            assertThat(meterRegistry.find(LocalRouteCache.REQUESTS_METRIC)
                    .tag(LocalRouteCache.RESULT_TAG, "stale_hit").counter()).isNotNull();
            assertThat(meterRegistry.find(LocalRouteCache.REQUESTS_METRIC)
                    .tag(LocalRouteCache.RESULT_TAG, "miss").counter()).isNotNull();
            assertThat(meterRegistry.find(LocalRouteCache.REQUESTS_METRIC)
                    .tag(LocalRouteCache.RESULT_TAG, "bypass").counter()).isNotNull();

            for (String result : new String[]{
                    "success", "evicted", "coalesced", "skipped_circuit_open", "rejected_queue_full", "failed"
            }) {
                assertThat(meterRegistry.find(RedirectServiceImpl.L1_REFRESH_REQUESTS_METRIC)
                        .tag(RedirectServiceImpl.RESULT_TAG, result).counter()).isNotNull();
            }
        }
    }

    @Nested
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
            "spring.datasource.url=jdbc:h2:mem:l1_cache_config_override_test;MODE=MySQL",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.datasource.username=sa",
            "spring.datasource.password=",
            "campaign-link.cache.bloom.warmup-on-startup=false",
            "CACHE_L1_ENABLED=false",
            "CACHE_L1_MAX_SIZE=2048",
            "CACHE_L1_TTL_SECONDS=45",
            "CACHE_L1_LOGICAL_EXPIRE_ENABLED=false",
            "CACHE_L1_STALE_TTL_SECONDS=600",
            "CACHE_L1_LOGICAL_TTL_JITTER_SECONDS=10",
            "CACHE_L1_REFRESH_THREADS=2",
            "CACHE_L1_REFRESH_QUEUE_CAPACITY=64"
    })
    class EnvOverridesBinding {

        @Autowired
        private L1RouteCacheProperties properties;

        @Autowired
        @Qualifier(RedirectConfig.L1_REFRESH_EXECUTOR_BEAN)
        private ExecutorService l1RefreshExecutor;

        @Test
        void bindsOverridesFromEnvironmentPlaceholders() {
            assertThat(properties.enabled()).isFalse();
            assertThat(properties.maxSize()).isEqualTo(2048L);
            assertThat(properties.ttlSeconds()).isEqualTo(45L);
            assertThat(properties.logicalExpireEnabled()).isFalse();
            assertThat(properties.staleTtlSeconds()).isEqualTo(600L);
            assertThat(properties.logicalTtlJitterSeconds()).isEqualTo(10L);
            assertThat(properties.refreshThreads()).isEqualTo(2);
            assertThat(properties.refreshQueueCapacity()).isEqualTo(64);
            assertThat(properties.physicalTtlSeconds()).isEqualTo(45L);

            ThreadPoolExecutor pool = (ThreadPoolExecutor) l1RefreshExecutor;
            assertThat(pool.getCorePoolSize()).isEqualTo(2);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(2);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(64);
        }
    }

    @Test
    void rejectsOutOfBoundsPropertiesDuringSpringConfigurationBinding() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(PropertiesOnlyConfig.class);

        runner.withPropertyValues("campaign-link.cache.l1.max-size=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.cache.l1.ttl-seconds=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.cache.l1.stale-ttl-seconds=-1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.cache.l1.logical-ttl-jitter-seconds=-1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.cache.l1.refresh-threads=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("campaign-link.cache.l1.refresh-queue-capacity=0")
                .run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "campaign-link.cache.l1.enabled=true",
                "campaign-link.cache.l1.max-size=1",
                "campaign-link.cache.l1.ttl-seconds=1",
                "campaign-link.cache.l1.logical-expire-enabled=true",
                "campaign-link.cache.l1.stale-ttl-seconds=0",
                "campaign-link.cache.l1.logical-ttl-jitter-seconds=0",
                "campaign-link.cache.l1.refresh-threads=1",
                "campaign-link.cache.l1.refresh-queue-capacity=1"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            L1RouteCacheProperties bound = context.getBean(L1RouteCacheProperties.class);
            assertThat(bound.enabled()).isTrue();
            assertThat(bound.maxSize()).isEqualTo(1L);
            assertThat(bound.ttlSeconds()).isEqualTo(1L);
            assertThat(bound.logicalExpireEnabled()).isTrue();
            assertThat(bound.staleTtlSeconds()).isZero();
            assertThat(bound.logicalTtlJitterSeconds()).isZero();
            assertThat(bound.refreshThreads()).isEqualTo(1);
            assertThat(bound.refreshQueueCapacity()).isEqualTo(1);
        });
    }

    @Configuration
    @EnableConfigurationProperties(L1RouteCacheProperties.class)
    static class PropertiesOnlyConfig {
    }
}
