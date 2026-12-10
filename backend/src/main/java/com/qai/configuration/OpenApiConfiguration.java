package com.qai.configuration;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI documentation. Two groups: {@code public} (/api/**, browser-facing) and {@code internal}
 * (/internal/**, service-to-service, token-protected). Exported copies live in docs/openapi/.
 */
@Configuration(proxyBeanMethods = false)
public class OpenApiConfiguration {

    public static final String INTERNAL_TOKEN_SCHEME = "internalToken";
    public static final String BEARER_SCHEME = "bearer";

    @Bean
    OpenAPI qaiOpenApi(@Value("${qai.version:0.1.0}") String version) {
        return new OpenAPI()
            .info(
                new Info()
                    .title("Q-AI API")
                    .version(version)
                    .description(
                        "Q-AI platform API. Contracts: packages/contracts/schemas/v1. " +
                            "Errors use application/problem+json (ApiError)."
                    )
            )
            .components(
                new Components()
                    .addSecuritySchemes(
                        BEARER_SCHEME,
                        new SecurityScheme()
                            .type(SecurityScheme.Type.HTTP)
                            .scheme("bearer")
                            .bearerFormat("JWT")
                            .description("Short-lived access token from POST /api/v1/auth/login or /refresh")
                    )
                    .addSecuritySchemes(
                    INTERNAL_TOKEN_SCHEME,
                    new SecurityScheme()
                        .type(SecurityScheme.Type.APIKEY)
                        .in(SecurityScheme.In.HEADER)
                        .name("X-Qai-Internal-Token")
                        .description(
                            "Shared service token for /internal/** (workers only)"
                        )
                )
            );
    }

    @Bean
    GroupedOpenApi publicApi() {
        return GroupedOpenApi.builder()
            .group("public")
            .pathsToMatch("/api/**")
            .build();
    }

    @Bean
    GroupedOpenApi internalApi() {
        return GroupedOpenApi.builder()
            .group("internal")
            .pathsToMatch("/internal/**")
            .build();
    }
}
