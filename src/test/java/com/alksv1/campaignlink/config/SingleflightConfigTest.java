package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.RouteSingleflight;
import com.alksv1.campaignlink.redirect.cache.SingleflightProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:singleflight_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class SingleflightConfigTest {

    @Autowired
    private SingleflightProperties properties;

    @Autowired
    private RouteSingleflight routeSingleflight;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void bindsDefaultSingleflightPropertiesFromApplicationYaml() {
        assertThat(properties.enabled()).isTrue();
        assertThat(routeSingleflight).isNotNull();
        assertThat(meterRegistry.find(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, "leader")
                .counter()).isNotNull();
        assertThat(meterRegistry.find(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, "coalesced")
                .counter()).isNotNull();
        assertThat(meterRegistry.find(RouteSingleflight.REQUESTS_METRIC)
                .tag(RouteSingleflight.RESULT_TAG, "bypass")
                .counter()).isNotNull();
        assertThat(meterRegistry.find(RouteSingleflight.INFLIGHT_METRIC).gauge()).isNotNull();
        assertThat(meterRegistry.find(RouteSingleflight.INFLIGHT_METRIC).gauge().value()).isZero();
    }
}
