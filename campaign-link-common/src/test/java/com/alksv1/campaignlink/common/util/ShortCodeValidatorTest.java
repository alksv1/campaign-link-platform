package com.alksv1.campaignlink.common.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShortCodeValidatorTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "AbCd1234",
            "00000000",
            "ZZZZZZZZ",
            "zzzzzzzz",
            "aB09XyZ1"
    })
    void acceptsValid8CharBase62ShortCodes(String shortCode) {
        assertThat(ShortCodeValidator.isValid(shortCode)).isTrue();
        assertThat(ShortCodeValidator.requireValid(shortCode)).isEqualTo(shortCode);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "AbCd123",
            "AbCd12345",
            "AbCd123 ",
            " AbCd123",
            "AbCd-123",
            "AbCd_123",
            "AbCd/123",
            "AbCd123\n",
            "中文短码1234"
    })
    void rejectsInvalidShortCodes(String invalidCode) {
        assertThat(ShortCodeValidator.isValid(invalidCode)).isFalse();
        assertThatThrownBy(() -> ShortCodeValidator.requireValid(invalidCode))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void exposesExpectedConstants() {
        assertThat(ShortCodeValidator.SHORT_CODE_LENGTH).isEqualTo(8);
        assertThat(ShortCodeValidator.BASE62_ALPHABET).hasSize(62);
    }
}
