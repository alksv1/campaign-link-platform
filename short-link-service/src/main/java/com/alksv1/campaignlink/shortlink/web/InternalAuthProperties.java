package com.alksv1.campaignlink.shortlink.web;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "short-link.internal-auth")
public record InternalAuthProperties(
        @DefaultValue("dev-internal-token-change-me") @NotBlank String token
) {
    public InternalAuthProperties {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("short-link.internal-auth.token must not be blank");
        }
    }
}
