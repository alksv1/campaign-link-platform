package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.contract.shortlink.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.*;

class ShortLinkInternalClientTest {
    @Test
    void usesInternalHeadersAndChecksResponses() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var paths = new ConcurrentLinkedQueue<String>();
        var json = JsonMapper.builder().build();
        var link = new ShortLinkResponse(1L, "id", "abcd1234", "https://example.com", ShortLinkStatus.ACTIVE,
                ShortLinkPolicyStatus.NORMAL, null, null, "default", "MARKETING", "1", 0, null, null);
        server.createContext("/internal/v1/links", exchange -> {
            String path = exchange.getRequestURI().getPath();
            var headers = exchange.getRequestHeaders();
            paths.add(exchange.getRequestMethod() + " " + path + " " + headers.getFirst("X-Internal-Token")
                    + " " + headers.getFirst("X-Request-Id"));
            exchange.getRequestBody().readAllBytes();
            Object data = path.endsWith("batch-sync") ? new BatchSyncPolicyResponse(2, true) : link;
            byte[] body = json.writeValueAsBytes(ApiResponse.ok(path.contains("empty") ? null : data));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (var ignored = MDC.putCloseable("requestId", "trace")) {
            var client = new ShortLinkInternalClient("http://127.0.0.1:" + server.getAddress().getPort(), "secret");
            var request = new CreateShortLinkRequest("id", "default", "MARKETING", "1", link.targetUrl(),
                    null, null, ShortLinkStatus.ACTIVE);
            assertThat(client.create(request)).isEqualTo(link);
            client.updateStatus(link.shortCode(), link.status());
            client.updateTarget(link.shortCode(), link.targetUrl());
            client.sync(new BatchSyncPolicyRequest("default", "MARKETING", "1", 1L,
                    ShortLinkPolicyStatus.NORMAL, null, null, true));
            assertThat(paths).containsExactly("POST /internal/v1/links secret trace",
                    "PATCH /internal/v1/links/abcd1234/status secret trace",
                    "PUT /internal/v1/links/abcd1234/target-url secret trace",
                    "POST /internal/v1/links/batch-sync secret trace");
            assertThatThrownBy(() -> client.updateStatus("empty", link.status())).isInstanceOf(RestClientException.class);
        } finally {
            server.stop(0);
        }
    }
}
