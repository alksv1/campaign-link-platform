package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.L2RouteCacheProperties;
import com.alksv1.campaignlink.redirect.cache.RouteSnapshot;
import com.alksv1.campaignlink.shortlink.entity.ShortLinkStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:l2_cache_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class L2RouteCacheConfigTest {

    @Autowired
    private L2RouteCacheProperties properties;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void bindsDefaultL2RouteCachePropertiesFromApplicationYaml() {
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.keyPrefix()).isEqualTo("cl:route:");
        assertThat(properties.ttlSeconds()).isEqualTo(300L);
        assertThat(properties.jitterSeconds()).isEqualTo(60L);
    }

    @Test
    void springObjectMapperRoundTripsRouteSnapshotWithLocalDateTimeAsPureJson() {
        RouteSnapshot original = new RouteSnapshot(
                "Cfg00001",
                "https://example.com/config-test",
                ShortLinkStatus.ACTIVE,
                null,
                LocalDateTime.of(2026, 6, 1, 8, 0, 0),
                LocalDateTime.of(2026, 6, 30, 23, 59, 59),
                "MARKETING",
                "100"
        );

        String json = objectMapper.writeValueAsString(original);
        assertThat(json)
                .doesNotContain("@class")
                .contains("2026-06-01T08:00:00")
                .contains("2026-06-30T23:59:59");

        RouteSnapshot restored = objectMapper.readValue(json, RouteSnapshot.class);
        assertThat(restored).isEqualTo(original);
    }
}
