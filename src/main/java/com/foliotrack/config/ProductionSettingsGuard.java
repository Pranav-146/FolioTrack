package com.foliotrack.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

// Production mode (FOLIOTRACK_PRODUCTION=true) refuses to start with any of .env.example's placeholder secrets.
// Off by default, deliberately: `cp .env.example .env`, the one-command compose stack and the CI smoke test all run
// on those placeholders, and must keep working. A real deployment switches it on (DEPLOYMENT.md).
//
// Checks every secret this process holds. The DB passwords are the ones the app logs in with, so if they pass, the
// database roles' passwords are not placeholders either. The two this process can't see are checked elsewhere: the
// superuser's (POSTGRES_PASSWORD, blanked in the app container) by docker/initdb/05-foliotrack-production-check.sh,
// and the password an EXISTING admin account already has by AdminBootstrap.
//
// The error names the variables, never their values.
@Component
public class ProductionSettingsGuard {

    @Autowired
    public ProductionSettingsGuard(@Value("${foliotrack.production:false}") boolean production,
                                   @Value("${foliotrack.jwt.secret:}") String jwtSecret,
                                   @Value("${foliotrack.admin.password:}") String adminPassword,
                                   @Value("${spring.datasource.password:}") String appDbPassword,
                                   @Value("${spring.flyway.password:}") String migrationDbPassword,
                                   @Value("${foliotrack.readonly-datasource.password:}") String readonlyDbPassword) {
        if (!production) {
            return;
        }
        List<String> offending = new ArrayList<>();
        check(offending, "JWT_SECRET", jwtSecret);
        check(offending, "ADMIN_PASSWORD", adminPassword);
        check(offending, "DB_APP_PASSWORD", appDbPassword);
        check(offending, "DB_MIGRATION_PASSWORD", migrationDbPassword);
        check(offending, "DB_READONLY_PASSWORD", readonlyDbPassword);
        if (!offending.isEmpty()) {
            throw new IllegalStateException("FOLIOTRACK_PRODUCTION=true, but these still hold a placeholder value "
                    + "from .env.example: " + String.join(", ", offending) + ". Generate real values (DEPLOYMENT.md, "
                    + "\"Secrets\").");
        }
    }

    private static void check(List<String> offending, String name, String value) {
        if (PlaceholderSecrets.isPlaceholder(value)) {
            offending.add(name);
        }
    }
}
