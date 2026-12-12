package ru.lyudvikov.cms;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {
    @Bean OpenAPI cmsApi() {
        return new OpenAPI().info(new Info().title("Multiformat Media CMS").version("1.0.0")
            .description("Java + PostgreSQL + Redis. Автор: Людвиков Иван Олегович"))
            .components(new Components().addSecuritySchemes("basicAuth",
                new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("basic")));
    }
    @Bean OpenApiCustomizer writeAuthorization() {
        return api -> api.getPaths().forEach((path,item) -> {
            if (path.equals("/api/contents") && item.getPost()!=null)
                item.getPost().addSecurityItem(new SecurityRequirement().addList("basicAuth"));
            if (path.equals("/api/contents/{id}")) {
                if (item.getPut()!=null) item.getPut().addSecurityItem(new SecurityRequirement().addList("basicAuth"));
                if (item.getDelete()!=null) item.getDelete().addSecurityItem(new SecurityRequirement().addList("basicAuth"));
            }
        });
    }
}
