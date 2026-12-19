package com.foliotrack.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.security.ApiErrorSecurityHandler;
import com.foliotrack.security.JwtProperties;
import com.foliotrack.security.TokenService;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;
import java.util.Objects;

// Who may call what. Spring Security runs as a chain of servlet filters in front of every controller:
// the bearer-token filter validates the JWT and stores the authenticated user (the "principal"), then the
// authorization filter checks the rules below. A request that fails either never reaches a controller.
//
// Rules live here, by URL, rather than as @PreAuthorize on controller methods: one place to read the whole
// access policy, and denials happen in the filter chain where ApiErrorSecurityHandler formats them, instead of
// as exceptions inside controllers (which GlobalExceptionHandler's catch-all would turn into 500s).
@Configuration
@EnableConfigurationProperties(JwtProperties.class)
public class SecurityConfig {

    private static final String AUTH_PATHS = "/api/auth/**";

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        ApiErrorSecurityHandler errors = new ApiErrorSecurityHandler(objectMapper);
        http
                // CSRF protection matters when the browser sends credentials automatically (cookies). Here the token is
                // only ever sent in the Authorization header, which a malicious page can't make the browser attach.
                .csrf(AbstractHttpConfigurer::disable)
                // Uses the CorsConfigurationSource bean from CorsConfig. Placed before authentication, so a preflight
                // (which never carries the token) gets its CORS answer instead of a 401.
                .cors(Customizer.withDefaults())
                // Every request carries its own token: no HTTP session, no JSESSIONID cookie
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(AUTH_PATHS).permitAll()
                        .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        // Lets an error raised while handling a request be rendered; a direct GET /error is still protected
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.PUT, "/api/instruments/*/price").hasRole("ADMIN")
                        // Deny-by-default for everything else, including any endpoint added later
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .bearerTokenResolver(bearerTokenResolver())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        // Bad or expired token
                        .authenticationEntryPoint(errors)
                        .accessDeniedHandler(errors))
                .exceptionHandling(exceptions -> exceptions
                        // No token at all on a protected URL
                        .authenticationEntryPoint(errors)
                        // Valid token, wrong role
                        .accessDeniedHandler(errors));
        return http.build();
    }

    // The bearer filter authenticates any request that carries a token, even on a permitAll URL, so a client
    // holding an expired token would get a 401 from the login endpoint itself. Auth endpoints ignore the header.
    private static BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver defaultResolver = new DefaultBearerTokenResolver();
        return request -> request.getRequestURI().startsWith("/api/auth/") ? null : defaultResolver.resolve(request);
    }

    // The token's "role" claim ("USER"/"ADMIN") becomes the authority ROLE_USER/ROLE_ADMIN, which hasRole() checks.
    // The principal's name is the "sub" claim, i.e. the user id.
    private static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName(TokenService.ROLE_CLAIM);
        roles.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }

    // Verifies every incoming token. Pinning HS256 means a token claiming another algorithm, including
    // "alg": "none", is rejected rather than trusted. On top of the signature it checks:
    //  - exp/nbf against the clock, allowing 60 s of skew (Spring's default);
    //  - iss equals our issuer;
    //  - exp is present at all: the timestamp check alone accepts a token with no expiry.
    @Bean
    public JwtDecoder jwtDecoder(JwtProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(properties.secretKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()),
                new JwtClaimValidator<>(JwtClaimNames.EXP, Objects::nonNull)));
        return decoder;
    }

    // Signs tokens in TokenService. HS256 is symmetric: the same secret signs and verifies, which is fine because
    // this app is the only issuer and the only verifier. (With separate services verifying tokens, RS256 would let
    // them hold only a public key.)
    @Bean
    public JwtEncoder jwtEncoder(JwtProperties properties) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(properties.secretKey()));
    }

    // BCrypt: salted and deliberately slow (cost 10, about 2^10 rounds), so a leaked hash is expensive to brute-force
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
