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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Objects;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@EnableConfigurationProperties(InternalAuthProperties.class)
public class InternalTokenAuthFilter extends OncePerRequestFilter {

    private static final String INTERNAL_SEGMENT = "internal";
    private static final int MAX_DECODE_PASSES = 4;

    private final byte[] expectedTokenBytes;
    private final ObjectMapper objectMapper;

    public InternalTokenAuthFilter(InternalAuthProperties properties, ObjectMapper objectMapper) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.expectedTokenBytes = properties.token().getBytes(StandardCharsets.UTF_8);
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !requiresInternalAuth(request);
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

    static boolean requiresInternalAuth(HttpServletRequest request) {
        if (request == null) {
            return true;
        }
        PathContainer parsedPath;
        try {
            parsedPath = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
        } catch (RuntimeException ex) {
            // Fail closed on malformed percent-encoding or unparseable servlet request paths
            return true;
        }
        if (targetsInternalSegment(parsedPath)) {
            return true;
        }
        return targetsInternalSegment(extractApplicationPath(request));
    }

    static boolean targetsInternalSegment(PathContainer pathContainer) {
        if (pathContainer == null) {
            return false;
        }
        Deque<String> normalizedSegments = new ArrayDeque<>();
        String firstRawSegment = null;
        for (PathContainer.Element element : pathContainer.elements()) {
            if (element instanceof PathContainer.PathSegment segment) {
                String decoded = decodeRepeatedlyLenient(segment.valueToMatch());
                if (decoded.indexOf('\0') >= 0) {
                    return true;
                }
                firstRawSegment = appendSplitSegments(decoded, normalizedSegments, firstRawSegment);
            }
        }
        return isInternalSegment(firstRawSegment) || isInternalSegment(normalizedSegments.peekFirst());
    }

    static boolean targetsInternalSegment(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return false;
        }
        String decodedOnce;
        try {
            decodedOnce = decodePercent(rawPath, true);
        } catch (IllegalArgumentException ex) {
            // Fail closed on malformed percent-encoding
            return true;
        }
        if (rawPath.indexOf('\0') >= 0 || decodedOnce.indexOf('\0') >= 0) {
            return true;
        }
        return targetsInternalRawSegmentFirst(rawPath)
                || targetsInternalDecodedPath(decodeRepeatedlyLenient(decodedOnce));
    }

    private static boolean targetsInternalRawSegmentFirst(String rawPath) {
        Deque<String> normalizedSegments = new ArrayDeque<>();
        String firstRawSegment = null;
        int start = 0;
        int length = rawPath.length();
        for (int i = 0; i <= length; i++) {
            if (i == length || rawPath.charAt(i) == '/' || rawPath.charAt(i) == '\\') {
                if (i > start) {
                    String stripped = stripMatrixParams(rawPath.substring(start, i));
                    String decoded = decodeRepeatedlyLenient(stripped);
                    if (decoded.indexOf('\0') >= 0) {
                        return true;
                    }
                    firstRawSegment = appendSplitSegments(decoded, normalizedSegments, firstRawSegment);
                }
                start = i + 1;
            }
        }
        return isInternalSegment(firstRawSegment) || isInternalSegment(normalizedSegments.peekFirst());
    }

    private static boolean targetsInternalDecodedPath(String decodedPath) {
        if (decodedPath.indexOf('\0') >= 0) {
            return true;
        }
        Deque<String> normalizedSegments = new ArrayDeque<>();
        String firstRawSegment = appendSplitSegments(decodedPath, normalizedSegments, null);
        return isInternalSegment(firstRawSegment) || isInternalSegment(normalizedSegments.peekFirst());
    }

    private static String appendSplitSegments(
            String value,
            Deque<String> normalizedSegments,
            String firstRawSegment
    ) {
        int start = 0;
        int length = value.length();
        for (int i = 0; i <= length; i++) {
            if (i == length || value.charAt(i) == '/' || value.charAt(i) == '\\') {
                if (i > start) {
                    String segment = stripMatrixParams(value.substring(start, i));
                    if (!segment.isEmpty() && !".".equals(segment)) {
                        if ("..".equals(segment)) {
                            if (!normalizedSegments.isEmpty()) {
                                normalizedSegments.removeLast();
                            }
                        } else {
                            if (firstRawSegment == null) {
                                firstRawSegment = segment;
                            }
                            normalizedSegments.addLast(segment);
                        }
                    }
                }
                start = i + 1;
            }
        }
        return firstRawSegment;
    }

    private static boolean isInternalSegment(String segment) {
        return segment != null && INTERNAL_SEGMENT.equals(segment.toLowerCase(Locale.ROOT));
    }

    private static String stripMatrixParams(String segment) {
        int semicolon = segment.indexOf(';');
        return semicolon >= 0 ? segment.substring(0, semicolon) : segment;
    }

    private static String decodeRepeatedlyLenient(String value) {
        String current = value;
        for (int pass = 0; pass < MAX_DECODE_PASSES; pass++) {
            if (current.indexOf('%') < 0) {
                break;
            }
            String next = decodePercent(current, false);
            if (next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String decodePercent(String source, boolean strict) {
        if (source.indexOf('%') < 0) {
            return source;
        }
        int length = source.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(length);
        boolean changed = false;
        for (int i = 0; i < length; i++) {
            char ch = source.charAt(i);
            if (ch == '%') {
                if (i + 2 >= length) {
                    if (strict) {
                        throw new IllegalArgumentException("Incomplete trailing percent-encoding sequence");
                    }
                    out.write(ch);
                    continue;
                }
                int hi = hexDigit(source.charAt(i + 1));
                int lo = hexDigit(source.charAt(i + 2));
                if (hi < 0 || lo < 0) {
                    if (strict) {
                        throw new IllegalArgumentException("Invalid percent-encoding sequence");
                    }
                    out.write(ch);
                    continue;
                }
                out.write((hi << 4) | lo);
                i += 2;
                changed = true;
                continue;
            }
            if (ch < 0x80) {
                out.write(ch);
            } else {
                int codePoint = source.codePointAt(i);
                byte[] utf8 = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8);
                out.write(utf8, 0, utf8.length);
                if (Character.isSupplementaryCodePoint(codePoint)) {
                    i++;
                }
            }
        }
        return changed ? out.toString(StandardCharsets.UTF_8) : source;
    }

    private static int hexDigit(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch - '0';
        }
        if (ch >= 'a' && ch <= 'f') {
            return ch - 'a' + 10;
        }
        if (ch >= 'A' && ch <= 'F') {
            return ch - 'A' + 10;
        }
        return -1;
    }

    private static String extractApplicationPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }
}
