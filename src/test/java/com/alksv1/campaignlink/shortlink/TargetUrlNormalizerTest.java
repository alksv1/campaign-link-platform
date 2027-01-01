package com.alksv1.campaignlink.shortlink;

import com.alksv1.campaignlink.shortlink.validation.TargetUrlNormalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TargetUrlNormalizerTest {

    @Test
    void normalizesChinesePathQueryAndFragmentToPureAscii() {
        String raw = "https://example.com/活动?tag=春招#详情";

        String normalized = TargetUrlNormalizer.normalize(raw);

        assertThat(normalized)
                .isEqualTo("https://example.com/%E6%B4%BB%E5%8A%A8?tag=%E6%98%A5%E6%8B%9B#%E8%AF%A6%E6%83%85");
        assertThat(TargetUrlNormalizer.isValid(raw)).isTrue();
        assertThat(TargetUrlNormalizer.normalize(normalized)).isEqualTo(normalized);
    }

    @Test
    void preservesValidAsciiUrlsIncludingPortsAndIpv6() {
        assertThat(TargetUrlNormalizer.normalize("http://example.com:8080/promo?a=1&b=2"))
                .isEqualTo("http://example.com:8080/promo?a=1&b=2");
        assertThat(TargetUrlNormalizer.normalize("https://[2001:db8::1]:8443/活动"))
                .isEqualTo("https://[2001:db8::1]:8443/%E6%B4%BB%E5%8A%A8");
    }

    @Test
    void enforcesMaxLengthAfterPercentEncoding() {
        String exactBoundaryRaw = "https://example.com/" + "活".repeat(225) + "abc";
        assertThat(exactBoundaryRaw.length()).isLessThan(TargetUrlNormalizer.MAX_LENGTH);

        String normalizedBoundary = TargetUrlNormalizer.normalize(exactBoundaryRaw);
        assertThat(normalizedBoundary.length()).isEqualTo(TargetUrlNormalizer.MAX_LENGTH);
        assertThat(TargetUrlNormalizer.isValid(exactBoundaryRaw)).isTrue();

        String overBoundaryRaw = exactBoundaryRaw + "d";
        assertThat(overBoundaryRaw.length()).isLessThan(TargetUrlNormalizer.MAX_LENGTH);
        assertThat(TargetUrlNormalizer.isValid(overBoundaryRaw)).isFalse();
        assertThatThrownBy(() -> TargetUrlNormalizer.normalize(overBoundaryRaw))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2048");

        URI legacyRedirectUri = TargetUrlNormalizer.toRedirectUri(overBoundaryRaw);
        assertThat(legacyRedirectUri.toASCIIString().length()).isEqualTo(TargetUrlNormalizer.MAX_LENGTH + 1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "example.com/path",
            "https:///path",
            "https://例子.测试/path",
            "https://example.com:0/path",
            "https://example.com:99999/path",
            "https://example.com/path with space",
            "https://example.com/bad\r\nX-Injected: 1",
            "https://example.com/bad%2"
    })
    void rejectsInvalidTargetUrls(String invalidUrl) {
        assertThat(TargetUrlNormalizer.isValid(invalidUrl)).isFalse();
        assertThatThrownBy(() -> TargetUrlNormalizer.normalize(invalidUrl))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TargetUrlNormalizer.toRedirectUri(invalidUrl))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
