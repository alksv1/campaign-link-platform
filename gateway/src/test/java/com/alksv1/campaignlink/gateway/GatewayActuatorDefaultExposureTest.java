package com.alksv1.campaignlink.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.config.location=classpath:application.yaml",
                "spring.cloud.nacos.discovery.enabled=false",
                "management.health.redis.enabled=false",
                "management.prometheus.metrics.export.enabled=true",
                "gateway.auth.secret=test-gateway-signing-secret-with-at-least-32-bytes"
        }
)
class GatewayActuatorDefaultExposureTest {

    @LocalServerPort
    private int port;

    @MockitoBean
    private ReactiveStringRedisTemplate redisTemplate;

    @Test
    void exposesOnlyHealthByDefaultAndBlocksPrometheusAndMetrics() {
        WebTestClient client = WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + port)
                .build();

        client.get().uri("/actuator/health").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        client.get().uri("/actuator/health/liveness").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        client.get().uri("/actuator/health/readiness").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("UP");
        client.get().uri("/actuator/prometheus").exchange()
                .expectStatus().isNotFound();
        client.get().uri("/actuator/metrics").exchange()
                .expectStatus().isNotFound();
    }
}
