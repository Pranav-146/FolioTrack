package com.foliotrack;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

// The bearer scheme adds an "Authorize" button to Swagger UI: paste the accessToken from /api/auth/login once
// and every call sends it. The default security requirement marks all endpoints as needing it; AuthController
// opts out with an empty @SecurityRequirements.
@SpringBootApplication
@OpenAPIDefinition(
        info = @Info(
                title = "FolioTrack API",
                version = "v1",
                description = "Simulated paper-trading platform: portfolio and trade management. "
                        + "Log in via /api/auth/login, then click Authorize and paste the accessToken."),
        security = @SecurityRequirement(name = FolioTrackApplication.BEARER_SCHEME))
@SecurityScheme(name = FolioTrackApplication.BEARER_SCHEME, type = SecuritySchemeType.HTTP, scheme = "bearer",
        bearerFormat = "JWT")
public class FolioTrackApplication {

    public static final String BEARER_SCHEME = "bearerAuth";

    public static void main(String[] args) {
        SpringApplication.run(FolioTrackApplication.class, args);
    }
}
