package com.alksv1.campaignlink.gateway.config;

import com.alksv1.campaignlink.common.auth.JwtTokenCodec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(GatewayAuthProperties.class)
public class GatewayConfig {

    @Bean
    JwtTokenCodec jwtTokenCodec(GatewayAuthProperties properties, Clock clock) {
        return new JwtTokenCodec(properties.secret(), clock);
    }
}
