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
// @Validated makes the app refuse to start if a value is missing, instead of failing on the first login.
@Validated
@ConfigurationProperties("foliotrack.jwt")
public record JwtProperties(@NotBlank String secret, @NotNull Duration ttl, @NotBlank String issuer) {

    // HS256 needs a key of at least 256 bits (RFC 7518 3.2); a shorter one is easier to brute-force.
    static final int MIN_SECRET_BYTES = 32;

    public SecretKey secretKey() {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            // Says what is wrong without echoing any part of the secret
            throw new IllegalStateException("JWT_SECRET must be at least " + MIN_SECRET_BYTES + " bytes for HS256");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    // Records generate toString() from every field; override so the secret can never end up in a log line
    @Override
    public String toString() {
        return "JwtProperties[ttl=" + ttl + ", issuer=" + issuer + ", secret=***]";
    }
}
