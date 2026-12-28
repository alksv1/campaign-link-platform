package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.DistributedLockProperties;
import com.alksv1.campaignlink.redirect.cache.RouteDistributedLock;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:distributed_lock_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class DistributedLockConfigTest {

    @Autowired
    private DistributedLockProperties properties;

    @Autowired
    private RouteDistributedLock routeDistributedLock;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void bindsDefaultDistributedLockPropertiesFromApplicationYaml() {
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.keyPrefix()).isEqualTo("cl:lock:route:");
        assertThat(properties.leaseMs()).isEqualTo(3000L);
        assertThat(properties.retryMaxAttempts()).isEqualTo(5);
        assertThat(properties.retryWaitMs()).isEqualTo(30L);

        assertThat(routeDistributedLock).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "acquired").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "contended").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "bypass").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "circuit_open").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.ACQUIRE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "error").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "released").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "expired").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "circuit_open").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.RELEASE_REQUESTS_METRIC)
                .tag(RouteDistributedLock.RESULT_TAG, "error").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteDistributedLock.FALLBACK_METRIC).counter()).isNotNull();
    }
}
