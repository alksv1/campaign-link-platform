package com.alksv1.campaignlink.config;

import com.alksv1.campaignlink.redirect.cache.BloomFilterProperties;
import com.alksv1.campaignlink.redirect.cache.RouteBloomFilter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:bloom_filter_config_test;MODE=MySQL",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class BloomFilterConfigTest {

    @MockitoBean(answers = Answers.RETURNS_DEEP_STUBS)
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private BloomFilterProperties properties;

    @Autowired
    private RouteBloomFilter routeBloomFilter;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void bindsDefaultBloomFilterPropertiesFromApplicationYamlAndRegistersMeters() {
        assertThat(properties.enabled()).isTrue();
        assertThat(properties.key()).isEqualTo("cl:bloom:route");
        assertThat(properties.expectedInsertions()).isEqualTo(1_000_000L);
        assertThat(properties.fpp()).isEqualTo(0.01);
        assertThat(properties.warmupOnStartup()).isTrue();
        assertThat(properties.warmupBatchSize()).isEqualTo(1000);

        assertThat(routeBloomFilter).isNotNull();
        assertThat(routeBloomFilter.readySentinelKey()).isEqualTo("cl:bloom:route:ready");
        assertThat(routeBloomFilter.bitSize()).isEqualTo(9_585_059L);
        assertThat(routeBloomFilter.hashFunctions()).isEqualTo(7);
        assertThat(routeBloomFilter.isReady()).isTrue();
        verify(stringRedisTemplate.opsForValue()).set("cl:bloom:route:ready", "1");

        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "passed").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "rejected").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "bypass").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "not_ready").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "circuit_open").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.REQUESTS_METRIC)
                .tag(RouteBloomFilter.RESULT_TAG, "error").counter()).isNotNull();
        assertThat(meterRegistry.find(RouteBloomFilter.WRITE_FAILED_METRIC).counter()).isNotNull();
    }
}
