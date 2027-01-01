package com.alksv1.campaignlink.common.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TargetUrlValidatorTest {

    @Test
    void normalizesUnicodePathQueryAndFragmentToPureAscii() {
        String raw = "https://example.com/活动?tag=春招#详情";

        String normalized = TargetUrlValidator.normalize(raw);

        assertThat(normalized)
                .isEqualTo("https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B#%E8%AF%A6%E6%83%85");
        assertThat(TargetUrlValidator.isValid(raw)).isTrue();
        assertThat(TargetUrlValidator.normalize(normalized)).isEqualTo(normalized);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://example.com",
            "http://example.com:8080/promo?a=1&b=2",
            "https://sub.domain.example.org/path/to/page",
            "https://8.8.8.8/dns-query",
            "https://172.15.0.1/public",
            "https://172.32.0.1/public",
            "https://[2001:db8::1]:8443/path",
            "https://[::ffff:8.8.8.8]/mapped-public"
    })
    void acceptsSafePublicHttpAndHttpsUrls(String url) {
        assertThat(TargetUrlValidator.isValid(url)).isTrue();
        assertThat(TargetUrlValidator.normalize(url)).isEqualTo(url);
        assertThat(TargetUrlValidator.toRedirectUri(url).toASCIIString()).isEqualTo(url);
    }

    @Test
    void enforcesMaxLengthAfterPercentEncoding() {
        String exactBoundaryRaw = "https://example.com/" + "活".repeat(225) + "abc";
        assertThat(exactBoundaryRaw.length()).isLessThan(TargetUrlValidator.MAX_LENGTH);

        String normalizedBoundary = TargetUrlValidator.normalize(exactBoundaryRaw);
        assertThat(normalizedBoundary).hasSize(TargetUrlValidator.MAX_LENGTH);
        assertThat(TargetUrlValidator.isValid(exactBoundaryRaw)).isTrue();

        String overBoundaryRaw = exactBoundaryRaw + "d";
        assertThat(TargetUrlValidator.isValid(overBoundaryRaw)).isFalse();
        assertThatThrownBy(() -> TargetUrlValidator.normalize(overBoundaryRaw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2048");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "data:text/html,<script>alert(1)</script>",
            "example.com/path",
            "https:///path",
            "https://例子.测试/path",
            "https://example.com:0/path",
            "https://example.com:99999/path",
            "https://example.com/path with space",
            "https://example.com/bad\r\nX-Injected: 1",
            "https://example.com/bad\u0085ctrl",
            "https://example.com/bad%2",
            "https://user:pass@example.com/secret",
            "https://admin@example.com/",
            "http://localhost/admin",
            "https://LOCALHOST.:8080/health",
            "http://api.localhost/internal",
            "http://127.0.0.1/admin",
            "http://127.255.255.254:8080/",
            "http://0.0.0.0/",
            "http://0.1.2.3/",
            "http://10.0.0.1/internal",
            "http://172.16.0.1/internal",
            "http://172.31.255.255/internal",
            "http://192.168.1.1/router",
            "http://169.254.169.254/latest/meta-data/",
            "http://2130706433/",
            "http://0177.0.0.1/",
            "http://0x7f000001/",
            "http://127.1/",
            "http://[::1]/admin",
            "http://[::]/",
            "http://[0:0:0:0:0:0:0:1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[::ffff:7f00:1]/",
            "http://[::ffff:10.0.0.1]/",
            "http://[::ffff:192.168.0.1]/",
            "http://[::127.0.0.1]/",
            "http://[fe80::1]/",
            "http://[fe80::1%25eth0]/",
            "http://[fc00::1]/",
            "http://[fd12:3456:789a::1]/",
            "http://[ff02::1]/"
    })
    void rejectsUnsafeOrMalformedTargetUrls(String invalidUrl) {
        assertThat(TargetUrlValidator.isValid(invalidUrl)).isFalse();
        assertThatThrownBy(() -> TargetUrlValidator.normalize(invalidUrl))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
