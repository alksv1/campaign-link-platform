package com.alksv1.campaignlink.campaign.auth;

import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.util.Assert;

import java.time.Clock;

@Configuration
public class AuthConfiguration {
    @Bean
    JwtTokenCodec jwtTokenCodec(@Value("${campaign.auth.secret}") String secret, Clock clock) {
        return new JwtTokenCodec(secret, clock);
    }

    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    @ConditionalOnProperty(name = "campaign.auth.bootstrap.enabled", havingValue = "true")
    ApplicationRunner bootstrap(AdminMapper admins, BCryptPasswordEncoder passwords,
                                @Value("${campaign.auth.bootstrap.username}") String username,
                                @Value("${campaign.auth.bootstrap.password}") String password) {
        return args -> {
            Assert.hasText(username, "Admin username required");
            if (admins.find(username) == null) {
                Assert.hasText(password, "Admin password required");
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
