package com.nivas.platform;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;

/**
 * One OpenAPI description per service, titled after it, with bearer auth wired
 * so Swagger UI's "Authorize" button works everywhere. Tokens come from
 * identity-service's {@code /api/v1/auth/login}.
 */
@AutoConfiguration
@ConditionalOnClass(OpenAPI.class)
public class NivasOpenApiAutoConfiguration {

    private static final String BEARER_SCHEME = "bearerAuth";

    @Bean
    @ConditionalOnMissingBean
    OpenAPI nivasOpenApi(Environment env) {
        String app = env.getProperty("spring.application.name", "nivas");
        return new OpenAPI()
                .info(new Info().title("Nivas " + app).version("v1")
                        .description("Part of the Nivas platform. Authenticate with `Authorization: Bearer "
                                + "<accessToken>` from identity-service's `/api/v1/auth/login`; every service "
                                + "verifies the token itself.")
                        .license(new License().name("MIT")))
                .components(new Components().addSecuritySchemes(BEARER_SCHEME, new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")))
                .addSecurityItem(new SecurityRequirement().addList(BEARER_SCHEME));
    }
}
