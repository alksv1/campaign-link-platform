package com.alksv1.campaignlink.shortlink.web;

import com.alksv1.campaignlink.common.api.ApiResponse;
import com.alksv1.campaignlink.common.api.ErrorCode;
import com.alksv1.campaignlink.common.api.InternalHeaders;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@EnableConfigurationProperties(InternalAuthProperties.class)
public class InternalTokenAuthFilter extends OncePerRequestFilter {

    private final byte[] expectedTokenBytes;
    private final ObjectMapper objectMapper;

    public InternalTokenAuthFilter(InternalAuthProperties properties, ObjectMapper objectMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.expectedTokenBytes = properties.token().getBytes(StandardCharsets.UTF_8);
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        PathContainer path = ServletRequestPathUtils.parse(request).pathWithinApplication();
        // A parent segment can bring us back to the root, where the internal API is mapped.
        int depth = 0;
        for (PathContainer.Element element : path.elements()) {
            if (!(element instanceof PathContainer.PathSegment segment)) {
                continue;
            }
            String value = segment.valueToMatch();
            if (value.isEmpty() || ".".equals(value)) {
                continue;
            }
            if ("..".equals(value)) {
                depth = Math.max(0, depth - 1);
                continue;
            }
            if (depth == 0 && "internal".equalsIgnoreCase(value)) {
                return false;
            }
            depth++;
        }
        return true;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String provided = request.getHeader(InternalHeaders.INTERNAL_TOKEN);
        if (provided != null
                && !provided.isBlank()
                && MessageDigest.isEqual(expectedTokenBytes, provided.getBytes(StandardCharsets.UTF_8))) {
            filterChain.doFilter(request, response);
            return;
        }

        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (requestId == null) {
            Object attr = request.getAttribute(InternalHeaders.REQUEST_ID);
            requestId = attr instanceof String s ? s : null;
        }

        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        ApiResponse<Void> body = ApiResponse.error(
                ErrorCode.INTERNAL_AUTH_FAILED,
                "Invalid or missing internal authentication token",
                requestId
        );
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }
}
