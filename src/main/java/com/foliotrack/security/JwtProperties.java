package com.foliotrack.security;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

// foliotrack.jwt.* from application.yml. The secret comes from the JWT_SECRET env var and is never committed or logged.
// @Validated plus the length check in the constructor make the app refuse to START if the secret is missing or
// weak, instead of failing on the first login. There is deliberately no default value anywhere.
//
// issuer and audience are what the decoder insists on (iss, aud). They are configurable so two deployments (say,
// staging and production) can't accept each other's tokens even if they were ever given the same secret.
@Validated
@ConfigurationProperties("foliotrack.jwt")
public record JwtProperties(@NotBlank String secret, @NotNull Duration ttl, @NotBlank String issuer,
                            @NotBlank String audience) {

    // HS256 needs a key of at least 256 bits (RFC 7518 3.2); a shorter one is easier to brute-force.
    static final int MIN_SECRET_BYTES = 32;

    public JwtProperties {
        // A null secret is left to @NotBlank, which reports it as a missing property
        if (secret != null && secret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            // Says what is wrong without echoing any part of the secret
            throw new IllegalArgumentException("JWT_SECRET must be at least " + MIN_SECRET_BYTES + " bytes for HS256");
        }
    }

    public SecretKey secretKey() {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    // Records generate toString() from every field; override so the secret can never end up in a log line
    @Override
    public String toString() {
        return "JwtProperties[ttl=" + ttl + ", issuer=" + issuer + ", audience=" + audience + ", secret=***]";
    }
}
