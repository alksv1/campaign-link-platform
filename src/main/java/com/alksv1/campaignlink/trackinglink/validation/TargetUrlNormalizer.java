package com.alksv1.campaignlink.trackinglink.validation;

import java.net.MalformedURLException;
import java.net.URI;

public final class TargetUrlNormalizer {

    public static final int MAX_LENGTH = 2048;

    private TargetUrlNormalizer() {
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
            throw new IllegalArgumentException("目标地址编码后长度不能超过 " + MAX_LENGTH + " 个字符");
        }
        return asciiUrl;
    }

    public static URI toRedirectUri(String rawTargetUrl) {
        if (rawTargetUrl == null || rawTargetUrl.isBlank()) {
            throw new IllegalArgumentException("目标地址不能为空");
        }
        try {
            URI parsed = URI.create(rawTargetUrl);
            String scheme = parsed.getScheme();
            boolean validScheme = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
            boolean validHost = parsed.getHost() != null && !parsed.getHost().isBlank();
            int port = parsed.getPort();
            boolean validPort = port == -1 || (port >= 1 && port <= 65535);
            if (!validScheme || !validHost || !validPort) {
                throw new IllegalArgumentException("目标地址必须是合法的 http 或 https URL");
            }

            String asciiUrl = parsed.toASCIIString();
            if (!isPurePrintableAscii(asciiUrl)) {
                throw new IllegalArgumentException("目标地址编码后包含非法非 ASCII 字符");
            }

            URI asciiUri = URI.create(asciiUrl);
            asciiUri.toURL();
            return asciiUri;
        } catch (MalformedURLException exception) {
            throw new IllegalArgumentException("目标地址必须是合法的 http 或 https URL", exception);
        }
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
}
