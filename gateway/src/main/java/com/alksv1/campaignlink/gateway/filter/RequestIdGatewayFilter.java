package com.alksv1.campaignlink.gateway.filter;

import com.alksv1.campaignlink.common.api.InternalHeaders;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.UUID;

@Component
@Order(RequestIdGatewayFilter.ORDER)
public class RequestIdGatewayFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;
    public static final String REQUEST_ID_ATTRIBUTE = InternalHeaders.REQUEST_ID;
    private static final int MAX_REQUEST_ID_LENGTH = 64;

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = resolveRequestId(exchange.getRequest().getHeaders().getFirst(InternalHeaders.REQUEST_ID));
        exchange.getAttributes().put(REQUEST_ID_ATTRIBUTE, requestId);

        ServerWebExchange mutated = exchange.mutate()
                .request(builder -> builder.headers(headers -> {
                    headers.remove(InternalHeaders.INTERNAL_TOKEN);
                    headers.remove(InternalHeaders.USER_ID);
                    headers.remove(InternalHeaders.USERNAME);
                    headers.set(InternalHeaders.REQUEST_ID, requestId);
                }))
                .build();

        mutated.getResponse().getHeaders().set(InternalHeaders.REQUEST_ID, requestId);
        mutated.getResponse().beforeCommit(() -> {
            mutated.getResponse().getHeaders().set(InternalHeaders.REQUEST_ID, requestId);
            return Mono.empty();
        });

        return chain.filter(mutated);
    }

    static String resolveRequestId(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String trimmed = headerValue.trim();
        if (trimmed.length() > MAX_REQUEST_ID_LENGTH || !isSafeRequestId(trimmed)) {
            return UUID.randomUUID().toString();
        }
        return trimmed;
    }

    private static boolean isSafeRequestId(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
