package com.alksv1.campaignlink.redirect;

import com.alksv1.campaignlink.redirect.config.RedirectConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Clock;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class RedirectConfigTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(RedirectConfig.class);

    @Test
    void defaultsToShanghaiTime() {
        contextRunner.run(context ->
                assertThat(context.getBean(Clock.class).getZone()).isEqualTo(ZoneId.of("Asia/Shanghai")));
    }

    @Test
    void usesConfiguredApplicationTimeZone() {
        contextRunner.withPropertyValues("campaign-link.time-zone=America/New_York")
                .run(context ->
                        assertThat(context.getBean(Clock.class).getZone()).isEqualTo(ZoneId.of("America/New_York")));
    }
}
