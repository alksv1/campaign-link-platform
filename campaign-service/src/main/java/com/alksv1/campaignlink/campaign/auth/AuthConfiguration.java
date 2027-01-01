package com.alksv1.campaignlink.campaign.auth;

import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(AuthConfiguration.BootstrapProperties.class)
public class AuthConfiguration {

    @ConfigurationProperties(prefix = "campaign.auth.bootstrap")
    public record BootstrapProperties(
            @DefaultValue("false") boolean enabled,
            String username,
            String password
    ) {
        public void validateForBootstrap() {
            if (username == null || username.isBlank()) {
                throw new IllegalStateException(
                        "campaign.auth.bootstrap.username must not be blank when bootstrap is enabled");
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException(
                        "campaign.auth.bootstrap.password must not be blank when bootstrap is enabled");
            }
        }
    }

    @Bean
    JwtTokenCodec jwtTokenCodec(@Value("${campaign.auth.secret}") String secret, Clock clock) {
        return new JwtTokenCodec(secret, clock);
    }

    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.auth.bootstrap.enabled", havingValue = "true", matchIfMissing = false)
    ApplicationRunner bootstrap(AdminMapper admins, BCryptPasswordEncoder passwords,
                                BootstrapProperties properties) {
        properties.validateForBootstrap();
        String username = properties.username().trim();
        String password = properties.password();
        return args -> {
            if (admins.find(username) == null) {
                try {
                    admins.insert(username, passwords.encode(password));
                } catch (DuplicateKeyException concurrentStartup) {
                    if (admins.find(username) == null) {
                        throw concurrentStartup;
                    }
                }
            }
        };
    }
}
