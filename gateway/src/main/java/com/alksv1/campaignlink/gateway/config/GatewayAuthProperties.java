package com.alksv1.campaignlink.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway.auth")
public record GatewayAuthProperties(String secret) {

    public GatewayAuthProperties {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("gateway.auth.secret must not be blank");
        }
    }
}
