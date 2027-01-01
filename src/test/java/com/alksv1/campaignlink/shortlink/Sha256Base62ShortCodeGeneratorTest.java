package com.alksv1.campaignlink.shortlink;

import com.alksv1.campaignlink.shortlink.service.impl.Sha256Base62ShortCodeGenerator;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class Sha256Base62ShortCodeGeneratorTest {

    private final Sha256Base62ShortCodeGenerator generator = new Sha256Base62ShortCodeGenerator();

    @Test
    void generatesFixedLengthBase62CodesWithRandomSalt() {
        String targetUrl = "https://example.com/landing?campaign=spring";
        Set<String> generated = new HashSet<>();

        for (int i = 0; i < 100; i++) {
            String code = generator.generate("MARKETING:1", targetUrl);
            assertThat(code)
                    .hasSize(Sha256Base62ShortCodeGenerator.SHORT_CODE_LENGTH)
                    .matches("^[0-9A-Za-z]{8}$");
            generated.add(code);
        }

        assertThat(generated).hasSize(100);
    }

    @Test
    void producesDeterministicOutputForSameInputsAndDifferentOutputForDifferentSalts() {
        String targetUrl = "https://example.com/promo";

        String first = generator.generate("MARKETING:42", targetUrl, "salt-alpha");
        String same = generator.generate("MARKETING:42", targetUrl, "salt-alpha");
        String differentSalt = generator.generate("MARKETING:42", targetUrl, "salt-beta");
        String differentBizKey = generator.generate("MARKETING:43", targetUrl, "salt-alpha");
        String differentUrl = generator.generate("MARKETING:42", "https://example.com/other", "salt-alpha");

        assertThat(first)
                .isEqualTo(same)
                .hasSize(Sha256Base62ShortCodeGenerator.SHORT_CODE_LENGTH)
                .matches("^[0-9A-Za-z]{8}$");
        assertThat(differentSalt).isNotEqualTo(first);
        assertThat(differentBizKey).isNotEqualTo(first);
        assertThat(differentUrl).isNotEqualTo(first);
    }
}
