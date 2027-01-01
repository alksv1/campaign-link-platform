package com.alksv1.campaignlink.gateway.filter;

import com.alksv1.campaignlink.common.api.ErrorCode;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

@Component
@Order(InternalPathBlockGatewayFilter.ORDER)
public class InternalPathBlockGatewayFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 10;

    private final GatewayErrorWriter errorWriter;

    public InternalPathBlockGatewayFilter(GatewayErrorWriter errorWriter) {
        this.errorWriter = Objects.requireNonNull(errorWriter, "errorWriter must not be null");
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (isInternalPath(exchange)) {
            return errorWriter.write(
                    exchange,
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN,
                    "Internal endpoints are not accessible through gateway"
            );
        }
        return chain.filter(exchange);
    }

    static boolean isInternalPath(ServerWebExchange exchange) {
        String rawPath = exchange.getRequest().getURI().getRawPath();
        String appPath = exchange.getRequest().getPath().pathWithinApplication().value();
        return startsWithInternalSegment(rawPath) || startsWithInternalSegment(appPath);
    }

    static boolean startsWithInternalSegment(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String rawSegment : path.split("/")) {
            String segment = UriUtils.decode(stripMatrixParams(rawSegment), StandardCharsets.UTF_8);
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            segments.addLast(segment);
        }
        return !segments.isEmpty() && "internal".equalsIgnoreCase(segments.peekFirst());
    }

    private static String stripMatrixParams(String segment) {
        int semicolon = segment.indexOf(';');
        return semicolon >= 0 ? segment.substring(0, semicolon) : segment;
    }
}
