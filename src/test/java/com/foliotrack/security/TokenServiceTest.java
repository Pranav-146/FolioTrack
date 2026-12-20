package com.foliotrack.security;

import com.foliotrack.domain.Role;
import com.foliotrack.domain.User;
import com.foliotrack.security.TokenService.IssuedToken;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Round-trips real tokens: TokenService signs, a NimbusJwtDecoder configured like the app's verifies.
// A fixed Clock makes issued-at and expiry exact. Expired and tampered tokens are covered end to end in
// SecurityConfigTest; this class checks the claims.
class TokenServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-19T10:00:00Z");
    private static final JwtProperties PROPERTIES =
            new JwtProperties("test-secret-that-is-at-least-32-bytes-long", Duration.ofMinutes(30), "foliotrack",
                    "foliotrack-api");

    private final TokenService tokenService = new TokenService(
            new NimbusJwtEncoder(new ImmutableSecret<>(PROPERTIES.secretKey())),
            PROPERTIES,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void tokenCarriesUserIdRoleIssuerAudienceVersionAndThirtyMinuteExpiry() {
        User admin = user(42L, Role.ADMIN);
        ReflectionTestUtils.setField(admin, "tokenVersion", 3);
        IssuedToken token = tokenService.issue(admin);

        Jwt jwt = decoderAt(NOW).decode(token.value());
        assertThat(jwt.getSubject()).isEqualTo("42");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("ADMIN");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("foliotrack");
        assertThat(jwt.getAudience()).containsExactly("foliotrack-api");
        assertThat(((Number) jwt.getClaim("token_version")).intValue()).isEqualTo(3);
        assertThat(jwt.getIssuedAt()).isEqualTo(NOW);
        assertThat(jwt.getExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
        assertThat(token.expiresAt()).isEqualTo(jwt.getExpiresAt());
        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256");
    }

    // The token is signed but NOT encrypted: anyone holding it can read the payload, so it must hold no
    // personal data or secrets, only the user id, role and token version
    @Test
    void tokenContainsNoPersonalData() {
        Jwt jwt = decoderAt(NOW).decode(tokenService.issue(user(42L, Role.USER)).value());

        assertThat(jwt.getClaims()).containsOnlyKeys("sub", "role", "token_version", "iss", "aud", "iat", "exp");
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() {
        JwtProperties other = new JwtProperties("a-completely-different-32-byte-secret!!", Duration.ofMinutes(30),
                "foliotrack", "foliotrack-api");
        String forged = new TokenService(new NimbusJwtEncoder(new ImmutableSecret<>(other.secretKey())), other,
                Clock.fixed(NOW, ZoneOffset.UTC)).issue(user(42L, Role.ADMIN)).value();

        assertThatThrownBy(() -> decoderAt(NOW).decode(forged)).isInstanceOf(JwtException.class);
    }

    // Refused when the properties are bound, i.e. at startup (see JwtPropertiesTest), not on first use
    @Test
    void secretShorterThan32BytesIsRefused() {
        assertThatThrownBy(() -> new JwtProperties("too-short", Duration.ofMinutes(30), "foliotrack", "foliotrack-api"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least 32 bytes")
                .hasMessageNotContaining("too-short");
    }

    @Test
    void propertiesNeverPrintTheSecret() {
        assertThat(PROPERTIES.toString()).doesNotContain(PROPERTIES.secret());
    }

    private static NimbusJwtDecoder decoderAt(Instant now) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(PROPERTIES.secretKey())
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // The expiry check runs against a clock pinned to `now`, not the real time
        JwtTimestampValidator timestamps = new JwtTimestampValidator();
        timestamps.setClock(Clock.fixed(now, ZoneOffset.UTC));
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamps, new JwtIssuerValidator("foliotrack")));
        return decoder;
    }

    private static User user(long id, Role role) {
        User user = new User("Dana Lee", "dana@example.com", new BigDecimal("100000.00"), "$2a$hash", role);
        ReflectionTestUtils.setField(user, "id", id);
        return user;
    }
}
