package com.foliotrack.security;

import com.foliotrack.service.AuthService;
import com.foliotrack.service.AuthService.AdminBootstrapResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

// Creates the first ADMIN when the app starts, from ADMIN_EMAIL / ADMIN_PASSWORD (env vars, via application.yml).
// Registration only ever creates USER accounts, so without this there would be no way to get an admin
// short of editing the database by hand.
//
// ApplicationRunner runs after the context is ready, i.e. after Flyway has migrated the schema.
// Nothing here logs the password, and the email is left out of logs too.
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);
    // Stricter than the 8 required at registration: this account can move every price in the system
    static final int MIN_ADMIN_PASSWORD_LENGTH = 12;

    private final AuthService authService;
    private final String email;
    private final String password;

    public AdminBootstrap(AuthService authService,
                          @Value("${foliotrack.admin.email:}") String email,
                          @Value("${foliotrack.admin.password:}") String password) {
        this.authService = authService;
        this.email = email;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean hasEmail = email != null && !email.isBlank();
        boolean hasPassword = password != null && !password.isBlank();
        if (!hasEmail && !hasPassword) {
            log.info("ADMIN_EMAIL/ADMIN_PASSWORD not set: no admin account bootstrapped");
            return;
        }
        // Misconfiguration stops startup with a clear message, rather than leaving a deployment with no admin
        if (!hasEmail || !hasPassword) {
            throw new IllegalStateException("Set both ADMIN_EMAIL and ADMIN_PASSWORD, or neither");
        }
        if (password.length() < MIN_ADMIN_PASSWORD_LENGTH) {
            throw new IllegalStateException("ADMIN_PASSWORD must be at least " + MIN_ADMIN_PASSWORD_LENGTH + " characters");
        }

        AdminBootstrapResult result = authService.bootstrapAdmin(email, password);
        switch (result) {
            case CREATED -> log.info("Admin account created from ADMIN_EMAIL");
            case ALREADY_EXISTS -> log.info("Admin account from ADMIN_EMAIL already exists; left unchanged");
            case EMAIL_TAKEN_BY_USER -> log.warn("ADMIN_EMAIL belongs to an existing non-admin account; it was NOT "
                    + "promoted. Use a different ADMIN_EMAIL.");
        }
    }
}
