package com.foliotrack.security;

import com.foliotrack.domain.User;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

// Issues the access token after a successful login or registration. Verifying tokens is not done here:
// Spring Security's resource-server filter does that on every request with the JwtDecoder from SecurityConfig.
@Component
public class TokenService {

    // Read by SecurityConfig's authorities converter: "ADMIN" becomes the authority ROLE_ADMIN
    public static final String ROLE_CLAIM = "role";
    // Compared with users.token_version on every request (TokenStateAuthenticationConverter)
    public static final String TOKEN_VERSION_CLAIM = "token_version";

    public record IssuedToken(String value, Instant expiresAt) {
    }

    private final JwtEncoder jwtEncoder;
    private final JwtProperties properties;
    // Injected rather than Instant.now(), so tests can pin "now" and assert exact issued-at/expiry times
    private final Clock clock;

    public TokenService(JwtEncoder jwtEncoder, JwtProperties properties, Clock clock) {
        this.jwtEncoder = jwtEncoder;
        this.properties = properties;
        this.clock = clock;
    }

    // Only the user id, role and token version go in. A JWT is signed, not encrypted, so anyone holding it can read
    // the payload; name and email stay out of it. aud names this API as the token's intended recipient.
    public IssuedToken issue(User user) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.ttl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.issuer())
                .audience(List.of(properties.audience()))
                .subject(user.getId().toString())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .claim(ROLE_CLAIM, user.getRole().name())
                .claim(TOKEN_VERSION_CLAIM, user.getTokenVersion())
                .build();
        // The header must name the algorithm explicitly: NimbusJwtEncoder defaults to RS256, which needs an RSA key
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new IssuedToken(token, expiresAt);
    }
}
