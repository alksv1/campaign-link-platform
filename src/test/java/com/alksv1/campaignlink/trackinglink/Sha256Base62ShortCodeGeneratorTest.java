package com.alksv1.campaignlink.trackinglink;

import com.alksv1.campaignlink.trackinglink.service.impl.Sha256Base62ShortCodeGenerator;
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
            String code = generator.generate(1L, targetUrl);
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

        String first = generator.generate(42L, targetUrl, "salt-alpha");
        String same = generator.generate(42L, targetUrl, "salt-alpha");
        String differentSalt = generator.generate(42L, targetUrl, "salt-beta");
        String differentCampaign = generator.generate(43L, targetUrl, "salt-alpha");
        String differentUrl = generator.generate(42L, "https://example.com/other", "salt-alpha");

        assertThat(first)
                .isEqualTo(same)
                .hasSize(Sha256Base62ShortCodeGenerator.SHORT_CODE_LENGTH)
                .matches("^[0-9A-Za-z]{8}$");
        assertThat(differentSalt).isNotEqualTo(first);
        assertThat(differentCampaign).isNotEqualTo(first);
        assertThat(differentUrl).isNotEqualTo(first);
    }
}
