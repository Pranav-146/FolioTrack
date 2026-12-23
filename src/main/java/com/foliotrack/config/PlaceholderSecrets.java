package com.foliotrack.config;

import java.util.List;
import java.util.Locale;

// The example secrets from .env.example. They are fine for a local stack and for CI, and must never protect anything
// real. A test keeps this list equal to .env.example's secrets and to the database container's check script
// (docker/initdb/05-foliotrack-production-check.sh).
public final class PlaceholderSecrets {

    public static final List<String> KNOWN = List.of(
            "change-me",
            "change-me-migration",
            "change-me-app",
            "change-me-too",
            "change-me-local-dev-only-jwt-secret-0123456789",
            "change-me-admin-password");

    // Every example value is built on this stem, so edits of them ("Change-Me-2027") are caught as well
    private static final String STEM = "change-me";

    private PlaceholderSecrets() {
    }

    // Blank is "not set", which the settings' own checks handle; it is not a placeholder
    public static boolean isPlaceholder(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        return KNOWN.contains(normalized) || normalized.contains(STEM);
    }
}
