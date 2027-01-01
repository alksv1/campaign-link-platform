package com.alksv1.campaignlink.campaign.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.AbstractEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AuthConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AuthConfiguration.class)
            .withBean(AdminMapper.class, () -> mock(AdminMapper.class))
            .withBean(Clock.class, Clock::systemUTC)
            .withPropertyValues(
                    "campaign.auth.secret=test-signing-secret-with-at-least-32-bytes",
                    "campaign.auth.bootstrap.username=admin",
                    "campaign.auth.bootstrap.password=secret"
            );

    @Test
    void applicationYamlDisablesAdminBootstrapByDefault() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yaml"));
        var environment = new AbstractEnvironment() {};
        sources.forEach(environment.getPropertySources()::addLast);

        assertThat(environment.getProperty("campaign.auth.bootstrap.enabled", Boolean.class)).isFalse();
    }

    @Test
    void bootstrapRunnerIsDisabledByDefaultAndEnabledWhenOptedIn() {
        runner.run(context -> assertThat(context).doesNotHaveBean(ApplicationRunner.class));

        runner.withPropertyValues("campaign.auth.bootstrap.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ApplicationRunner.class));

        runner.withPropertyValues("campaign.auth.bootstrap.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(ApplicationRunner.class));
    }
}
