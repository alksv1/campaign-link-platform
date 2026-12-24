package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.L1RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.LocalRouteCache;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:l1_cache_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class L1RouteCacheConfigTest {

    @Autowired
    private L1RouteCacheProperties properties;

    @Autowired
    private LocalRouteCache localRouteCache;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void bindsDefaultL1RouteCachePropertiesFromApplicationYaml() {
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.maxSize()).isEqualTo(10_000L);
        assertThat(properties.ttlSeconds()).isEqualTo(30L);
        assertThat(localRouteCache).isNotNull();
        assertThat(meterRegistry.find(LocalRouteCache.SIZE_METRIC).gauge()).isNotNull();
    }
}
