package com.foliotrack.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.time.Duration;
import java.util.List;

// Lets the React dev server (a different origin: port 5173) call the API from the browser.
// Only that one origin is allowed, with only the methods and headers the dashboard sends; every other origin's
// preflight gets a 403. Server-to-server callers (curl, Postman) don't send Origin and are unaffected.
//
// A CorsConfigurationSource bean (instead of WebMvcConfigurer.addCorsMappings) because Spring Security's CorsFilter
// must answer preflights BEFORE authentication: a browser never sends the Authorization header on a preflight.
@Configuration
public class CorsConfig {

    @Bean
    public CorsConfigurationSource corsConfigurationSource(@Value("${foliotrack.cors.allowed-origin}") String allowedOrigin) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of(allowedOrigin));
        // PUT: the admin price update
        config.setAllowedMethods(List.of("GET", "POST", "PUT"));
        // Authorization carries the JWT; Idempotency-Key is required on order placement from the next phase
        config.setAllowedHeaders(List.of("Content-Type", "Authorization", "Idempotency-Key"));
        // No cookies are used, so credentials stay off: a token in a header isn't a "credential" in the CORS sense
        config.setAllowCredentials(false);
        // Browsers may cache the preflight answer for an hour instead of repeating it before every call
        config.setMaxAge(Duration.ofHours(1));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }
}
