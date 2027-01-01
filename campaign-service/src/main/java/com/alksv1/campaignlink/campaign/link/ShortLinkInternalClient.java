package com.alksv1.campaignlink.campaign.link;

import com.alksv1.campaignlink.campaign.web.RequestIdFilter;
import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.InternalHeaders;
import com.alksv1.campaignlink.common.contract.shortlink.*;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;

@Component
public class ShortLinkInternalClient {
    private static final String LINKS = "/internal/v1/links";
    private static final String LB_PREFIX = "lb://";
    private final RestClient client;

    public ShortLinkInternalClient(String baseUrl, String token) {
        this(baseUrl, token, (LoadBalancerClient) null);
    }

    @Autowired
    public ShortLinkInternalClient(@Value("${campaign.short-link.base-url}") String baseUrl,
                                   @Value("${campaign.short-link.token}") String token,
                                   ObjectProvider<LoadBalancerClient> loadBalancerClientProvider) {
        this(baseUrl, token, loadBalancerClientProvider != null
                ? loadBalancerClientProvider.getIfAvailable()
                : null);
    }

    ShortLinkInternalClient(String baseUrl, String token, LoadBalancerClient loadBalancerClient) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(2));
        var builder = RestClient.builder().requestFactory(factory)
                .defaultHeader(InternalHeaders.INTERNAL_TOKEN, token)
                .defaultRequest(request -> {
                    String requestId = MDC.get(RequestIdFilter.MDC_KEY);
                    if (requestId != null) {
                        request.header(InternalHeaders.REQUEST_ID, requestId);
                    }
                });
        String resolvedBaseUrl = baseUrl;
        if (baseUrl != null && baseUrl.regionMatches(true, 0, LB_PREFIX, 0, LB_PREFIX.length())) {
            if (loadBalancerClient == null) {
                throw new IllegalStateException("LoadBalancerClient is required for lb:// short-link base-url");
            }
            resolvedBaseUrl = "http://" + baseUrl.substring(LB_PREFIX.length());
            var interceptor = new LoadBalancerInterceptor(loadBalancerClient);
            builder.requestInterceptor((request, body, execution) -> {
                try {
                    return interceptor.intercept(request, body, execution);
                } catch (IllegalStateException noInstances) {
                    throw new RestClientException("No available short-link-service instance", noInstances);
                }
            });
        }
        client = builder.baseUrl(resolvedBaseUrl).build();
    }

    public ShortLinkResponse create(CreateShortLinkRequest request) {
        return result(client.post().uri(LINKS).body(request));
    }

    public ShortLinkResponse updateTarget(String code, String url) {
        return result(client.put().uri(LINKS + "/{code}/target-url", code).body(new UpdateTargetUrlRequest(url)));
    }

    public ShortLinkResponse updateStatus(String code, ShortLinkStatus status) {
        return result(client.patch().uri(LINKS + "/{code}/status", code).body(new UpdateShortLinkStatusRequest(status)));
    }

    public void sync(BatchSyncPolicyRequest request) {
        ApiResponse<BatchSyncPolicyResponse> response = client.post().uri(LINKS + "/batch-sync").body(request)
                .retrieve().body(new ParameterizedTypeReference<>() {});
        unwrap(response);
    }

    private ShortLinkResponse result(RestClient.RequestHeadersSpec<?> request) {
        ApiResponse<ShortLinkResponse> response = request.retrieve().body(new ParameterizedTypeReference<>() {});
        return unwrap(response);
    }

    private <T> T unwrap(ApiResponse<T> response) {
        if (response == null || !ApiResponse.OK_CODE.equals(response.code()) || response.data() == null) {
            throw new RestClientException("Invalid short-link response");
        }
        return response.data();
    }
}
