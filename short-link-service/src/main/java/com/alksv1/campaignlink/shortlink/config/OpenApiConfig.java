package com.alksv1.campaignlink.shortlink.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.tags.Tag;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI shortLinkOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Short Link Service API")
                        .description("Standalone high-concurrency short link management and HTTP 302 redirect service.")
                        .version("v1.0.0"))
                .tags(List.of(
                        new Tag().name("Redirect").description("Public HTTP 302 short link redirect endpoint"),
                        new Tag().name("Internal Short Links").description("Internal service-to-service short link management API")
                ));
    }
}
