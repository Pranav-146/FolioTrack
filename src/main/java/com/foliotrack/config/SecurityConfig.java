package com.foliotrack.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.security.ApiErrorSecurityHandler;
import com.foliotrack.security.AskLimitsProperties;
import com.foliotrack.security.AskRateLimitProperties;
import com.foliotrack.security.AuthRateLimitProperties;
import com.foliotrack.security.JwtProperties;
import com.foliotrack.security.TokenStateAuthenticationConverter;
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
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;

import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Set;

// Who may call what. Spring Security runs as a chain of servlet filters in front of every controller:
// the bearer-token filter validates the JWT and stores the authenticated user (the "principal"), then the
// authorization filter checks the rules below. A request that fails either never reaches a controller.
//
// Rules live here, by URL, rather than as @PreAuthorize on controller methods: one place to read the whole
// access policy, and denials happen in the filter chain where ApiErrorSecurityHandler formats them, instead of
// as exceptions inside controllers (which GlobalExceptionHandler's catch-all would turn into 500s).
@Configuration
@EnableConfigurationProperties({JwtProperties.class, AuthRateLimitProperties.class, AskRateLimitProperties.class,
        AskLimitsProperties.class})
public class SecurityConfig {

    private static final String LOGOUT_PATH = "/api/auth/logout";
    private static final String AUTH_PATHS = "/api/auth/**";
    // The endpoints a caller uses to GET a token, so they must never require (or even look at) one
    private static final Set<String> TOKEN_ISSUING_PATHS = Set.of("/api/auth/login", "/api/auth/register");

    // java:S4502 flags every csrf().disable(). Reviewed and intentional: see the CSRF comment below and
    // SecurityConfigTest's no-Set-Cookie tests. Scoped to this one rule; revisit if auth ever uses cookies.
    @SuppressWarnings("java:S4502")
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper objectMapper,
                                                   UserRepository userRepository) throws Exception {
        ApiErrorSecurityHandler errors = new ApiErrorSecurityHandler(objectMapper);
        http
                // CSRF is disabled ONLY because this API is stateless and bearer-token-only. A CSRF attack works by
                // getting the victim's browser to send a request that carries credentials the browser attaches on its
                // own, i.e. cookies or HTTP auth. This API issues no cookies and keeps no session (STATELESS below,
                // and SecurityConfigTest asserts no Set-Cookie is ever sent); the only credential is the token in the
                // Authorization header, which the client's JavaScript adds and another site's page cannot.
                // If authentication ever moves to a cookie (e.g. an HttpOnly token cookie), CSRF protection must be
                // turned back on.
                .csrf(AbstractHttpConfigurer::disable)
                // Uses the CorsConfigurationSource bean from CorsConfig. Placed before authentication, so a preflight
                // (which never carries the token) gets its CORS answer instead of a 401.
                .cors(Customizer.withDefaults())
                // Every request carries its own token: no HTTP session, no JSESSIONID cookie
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                // Spring's session-based logout filter isn't used; POST /api/auth/logout is our own endpoint
                .logout(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth
                        // First match wins, so logout is carved out of the public auth paths: it needs a valid token
                        .requestMatchers(HttpMethod.POST, LOGOUT_PATH).authenticated()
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
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(new TokenStateAuthenticationConverter(userRepository)))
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
    // holding an expired token would get a 401 from the login endpoint itself. Login and register ignore the header.
    // (Logout is not in the set: it needs the token, to know whose tokens to revoke.)
    private static BearerTokenResolver bearerTokenResolver() {
        DefaultBearerTokenResolver defaultResolver = new DefaultBearerTokenResolver();
        return request -> TOKEN_ISSUING_PATHS.contains(request.getRequestURI()) ? null : defaultResolver.resolve(request);
    }

    // Verifies every incoming token. Pinning HS256 means a token claiming another algorithm, including
    // "alg": "none", is rejected rather than trusted. On top of the signature it checks:
    //  - exp/nbf against the clock, allowing 60 s of skew (Spring's default);
    //  - iss equals our issuer;
    //  - aud contains our audience: a token minted for some other API with the same key isn't accepted here;
    //  - exp is present at all: the timestamp check alone accepts a token with no expiry.
    // Then TokenStateAuthenticationConverter checks the token against the database (logout, role).
    @Bean
    public JwtDecoder jwtDecoder(JwtProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(properties.secretKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(properties.issuer()),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD,
                        aud -> aud != null && aud.contains(properties.audience())),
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
