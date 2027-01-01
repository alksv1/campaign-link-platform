package com.alksv1.campaignlink.common.util;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.Locale;

/**
 * Pure static validator and ASCII normalizer for redirect target URLs.
 * Enforces http/https schemes, rejects embedded userinfo, control characters,
 * localhost, loopback, unspecified, private, and link-local literal IPs without blocking DNS calls.
 */
public final class TargetUrlValidator {

    public static final int MAX_LENGTH = 2048;

    private TargetUrlValidator() {
    }

    public static boolean isValid(String rawTargetUrl) {
        try {
            normalize(rawTargetUrl);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    public static String normalize(String rawTargetUrl) {
        String asciiUrl = toRedirectUri(rawTargetUrl).toASCIIString();
        if (asciiUrl.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Target URL encoded length must not exceed " + MAX_LENGTH + " characters");
        }
        return asciiUrl;
    }

    public static URI toRedirectUri(String rawTargetUrl) {
        if (rawTargetUrl == null || rawTargetUrl.isBlank()) {
            throw new IllegalArgumentException("Target URL must not be blank");
        }
        if (containsControlOrSpace(rawTargetUrl)) {
            throw new IllegalArgumentException("Target URL must not contain whitespace or control characters");
        }
        try {
            URI parsed = URI.create(rawTargetUrl);
            String scheme = parsed.getScheme();
            boolean validScheme = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            if (!validScheme) {
                throw new IllegalArgumentException("Target URL must use http or https scheme");
            }
            if (parsed.getRawUserInfo() != null || parsed.getUserInfo() != null) {
                throw new IllegalArgumentException("Target URL must not contain embedded userinfo");
            }
            String host = parsed.getHost();
            int port = parsed.getPort();
            boolean validHost = host != null && !host.isBlank();
            boolean validPort = port == -1 || (port >= 1 && port <= 65535);
            if (!validHost || !validPort) {
                throw new IllegalArgumentException("Target URL must have a valid host and port");
            }
            if (isForbiddenHost(host)) {
                throw new IllegalArgumentException("Target URL host is not allowed: " + host);
            }

            String asciiUrl = parsed.toASCIIString();
            if (!isPurePrintableAscii(asciiUrl)) {
                throw new IllegalArgumentException("Target URL contains invalid non-ASCII characters");
            }

            URI asciiUri = URI.create(asciiUrl);
            asciiUri.toURL();
            return asciiUri;
        } catch (MalformedURLException exception) {
            throw new IllegalArgumentException("Target URL must be a valid http or https URL", exception);
        }
    }

    private static boolean containsControlOrSpace(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch <= 0x20 || ch == 0x7F || (ch >= 0x80 && ch <= 0x9F)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPurePrintableAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x21 || ch > 0x7E) {
                return false;
            }
        }
        return true;
    }

    private static boolean isForbiddenHost(String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) {
            return true;
        }
        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            return true;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            String literal = host.substring(1, host.length() - 1);
            if (literal.indexOf('%') >= 0) {
                return true;
            }
            byte[] ipv6 = parseIpv6Literal(literal);
            return ipv6 == null || isForbiddenIpv6(ipv6);
        }
        if (looksLikeNumericHost(host)) {
            int[] ipv4 = parseCanonicalIpv4(host);
            return ipv4 == null || isForbiddenIpv4(ipv4[0], ipv4[1], ipv4[2], ipv4[3]);
        }
        return false;
    }

    private static boolean looksLikeNumericHost(String host) {
        String[] labels = host.split("\\.", -1);
        if (labels.length == 0) {
            return true;
        }
        for (String label : labels) {
            if (label.isEmpty() || !isNumericLabel(label)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isNumericLabel(String label) {
        if (label.startsWith("0x") && label.length() > 2) {
            for (int i = 2; i < label.length(); i++) {
                if (Character.digit(label.charAt(i), 16) < 0) {
                    return false;
                }
            }
            return true;
        }
        for (int i = 0; i < label.length(); i++) {
            char ch = label.charAt(i);
            if (ch < '0' || ch > '9') {
                return false;
            }
        }
        return true;
    }

    private static int[] parseCanonicalIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                char ch = part.charAt(j);
                if (ch < '0' || ch > '9') {
                    return null;
                }
                value = value * 10 + (ch - '0');
            }
            if (value > 255) {
                return null;
            }
            octets[i] = value;
        }
        return octets;
    }

    private static boolean isForbiddenIpv4(int a, int b, int c, int d) {
        if (a == 0) {
            return true; // 0.0.0.0/8 (unspecified / this network)
        }
        if (a == 127) {
            return true; // 127.0.0.0/8 (loopback)
        }
        if (a == 10) {
            return true; // 10.0.0.0/8 (RFC 1918 private)
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return true; // 172.16.0.0/12 (RFC 1918 private)
        }
        if (a == 192 && b == 168) {
            return true; // 192.168.0.0/16 (RFC 1918 private)
        }
        return a == 169 && b == 254; // 169.254.0.0/16 (link-local / cloud metadata)
    }

    private static byte[] parseIpv6Literal(String literal) {
        if (literal.isEmpty()) {
            return null;
        }
        String normalized = literal;
        int dotIndex = normalized.indexOf('.');
        if (dotIndex >= 0) {
            int lastColon = normalized.lastIndexOf(':');
            if (lastColon < 0) {
                return null;
            }
            int[] ipv4 = parseCanonicalIpv4(normalized.substring(lastColon + 1));
            if (ipv4 == null) {
                return null;
            }
            int hi = (ipv4[0] << 8) | ipv4[1];
            int lo = (ipv4[2] << 8) | ipv4[3];
            normalized = normalized.substring(0, lastColon + 1)
                    + Integer.toHexString(hi) + ":" + Integer.toHexString(lo);
        }

        int doubleColon = normalized.indexOf("::");
        if (doubleColon >= 0 && normalized.indexOf("::", doubleColon + 2) >= 0) {
            return null;
        }

        int[] groups = new int[8];
        if (doubleColon >= 0) {
            String leftPart = normalized.substring(0, doubleColon);
            String rightPart = normalized.substring(doubleColon + 2);
            int[] leftGroups = leftPart.isEmpty() ? new int[0] : parseHexGroups(leftPart);
            int[] rightGroups = rightPart.isEmpty() ? new int[0] : parseHexGroups(rightPart);
            if (leftGroups == null || rightGroups == null || leftGroups.length + rightGroups.length >= 8) {
                return null;
            }
            System.arraycopy(leftGroups, 0, groups, 0, leftGroups.length);
            System.arraycopy(rightGroups, 0, groups, 8 - rightGroups.length, rightGroups.length);
        } else {
            int[] parsed = parseHexGroups(normalized);
            if (parsed == null || parsed.length != 8) {
                return null;
            }
            System.arraycopy(parsed, 0, groups, 0, 8);
        }

        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            bytes[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
            bytes[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return bytes;
    }

    private static int[] parseHexGroups(String segment) {
        String[] parts = segment.split(":", -1);
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 4) {
                return null;
            }
            int value = 0;
            for (int j = 0; j < part.length(); j++) {
                int digit = Character.digit(part.charAt(j), 16);
                if (digit < 0) {
                    return null;
                }
                value = (value << 4) | digit;
            }
            values[i] = value;
        }
        return values;
    }

    private static boolean isForbiddenIpv6(byte[] bytes) {
        int first = bytes[0] & 0xFF;
        int second = bytes[1] & 0xFF;
        if ((first & 0xFE) == 0xFC) {
            return true; // fc00::/7 (unique local)
        }
        if (first == 0xFE && (second & 0xC0) == 0x80) {
            return true; // fe80::/10 (link-local)
        }
        if (first == 0xFF) {
            return true; // ff00::/8 (multicast)
        }
        boolean firstTenZero = true;
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                firstTenZero = false;
                break;
            }
        }
        if (firstTenZero) {
            // IPv4-mapped ::ffff:a.b.c.d
            if ((bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                return isForbiddenIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF, bytes[15] & 0xFF);
            }
            if (bytes[10] == 0 && bytes[11] == 0) {
                // Unspecified :: or loopback ::1
                if (bytes[12] == 0 && bytes[13] == 0 && bytes[14] == 0 && (bytes[15] == 0 || bytes[15] == 1)) {
                    return true;
                }
                // IPv4-compatible ::a.b.c.d
                return isForbiddenIpv4(bytes[12] & 0xFF, bytes[13] & 0xFF, bytes[14] & 0xFF, bytes[15] & 0xFF);
            }
        }
        return false;
    }
}
