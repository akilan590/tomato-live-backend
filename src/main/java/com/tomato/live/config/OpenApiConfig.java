package com.tomato.live.config;

import com.tomato.live.dto.ApiError;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.JsonSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;
import java.util.Set;

@Configuration
@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
public class OpenApiConfig {
    @Bean
    OpenApiCustomizer contracts() {
        var publicPaths = Set.of("/health", "/api/auth/register", "/api/auth/login",
                "/api/eval/actors", "/api/payments/webhook");
        var errors = Map.of("400", "Invalid input", "401", "Missing or invalid credentials or signature",
                "403", "Role or ownership denied", "404", "Resource not found", "409", "State or uniqueness conflict",
                "500", "Internal error");
        return api -> {
            ModelConverters.getInstance().read(ApiError.class).forEach(api.getComponents()::addSchemas);
            api.getPaths().forEach((path, item) -> item.readOperations().forEach(operation -> {
                if (!publicPaths.contains(path)) {
                    operation.addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
                }
                if (operation.getParameters() != null) {
                    operation.getParameters().removeIf(p -> "path".equals(p.getIn()) && !path.contains("{" + p.getName() + "}"));
                }
                errors.forEach((code, description) -> operation.getResponses().putIfAbsent(code,
                        new ApiResponse().description(description).content(new Content().addMediaType(
                                "application/json", new MediaType().schema(new JsonSchema().$ref("#/components/schemas/ApiError"))))));
            }));
        };
    }
}
