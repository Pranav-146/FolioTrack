package com.foliotrack.security;

import com.foliotrack.config.PlaceholderSecrets;
import com.foliotrack.service.AuthService;
import com.foliotrack.service.AuthService.AdminBootstrapResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// The startup wiring around AuthService.bootstrapAdmin: when to run it, and when to refuse to start.
@ExtendWith(MockitoExtension.class)
class AdminBootstrapTest {

    @Mock
    private AuthService authService;

    @Test
    void doesNothingWhenNeitherVariableIsSet() {
        assertThatCode(() -> new AdminBootstrap(authService, "", "").run(null)).doesNotThrowAnyException();

        verifyNoInteractions(authService);
    }

    // Half a configuration is almost certainly a mistake; failing at startup beats silently having no admin
    @ParameterizedTest
    @CsvSource(value = {"admin@example.com,''", "'',admin-password-123"})
    void refusesToStartWhenOnlyOneVariableIsSet(String email, String password) {
        AdminBootstrap bootstrap = new AdminBootstrap(authService, email, password);

        assertThatThrownBy(() -> bootstrap.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ADMIN_EMAIL and ADMIN_PASSWORD");

        verifyNoInteractions(authService);
    }

    @Test
    void refusesToStartWithAShortAdminPasswordWithoutEchoingIt() {
        AdminBootstrap bootstrap = new AdminBootstrap(authService, "admin@example.com", "short-pw");

        assertThatThrownBy(() -> bootstrap.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 12 characters")
                .hasMessageNotContaining("short-pw");

        verifyNoInteractions(authService);
    }

    @Test
    void createsTheAdminWhenBothVariablesAreSet() {
        when(authService.bootstrapAdmin("admin@example.com", "admin-password-123")).thenReturn(AdminBootstrapResult.CREATED);

        new AdminBootstrap(authService, "admin@example.com", "admin-password-123").run(null);

        verify(authService).bootstrapAdmin("admin@example.com", "admin-password-123");
    }

    // ---- Phase U8: ADMIN_PASSWORD does not rotate an admin that already exists ----

    // Switching an existing volume to production mode: the admin created earlier may still have the example password,
    // whatever ADMIN_PASSWORD says now. Detected, and startup refused, without echoing any password.
    @Test
    void inProductionModeAnExistingAdminWithAPlaceholderPasswordStopsStartup() {
        when(authService.bootstrapAdmin("admin@example.com", "a-new-strong-password-1"))
                .thenReturn(AdminBootstrapResult.ALREADY_EXISTS);
        when(authService.anyAdminHasPassword(PlaceholderSecrets.KNOWN)).thenReturn(true);
        AdminBootstrap bootstrap = new AdminBootstrap(authService, "admin@example.com", "a-new-strong-password-1", true);

        assertThatThrownBy(() -> bootstrap.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder")
                .hasMessageContaining("DEPLOYMENT.md")
                .hasMessageNotContaining("change-me-admin-password")
                .hasMessageNotContaining("a-new-strong-password-1");
    }

    @Test
    void inProductionModeAnExistingAdminWithARealPasswordStarts() {
        when(authService.bootstrapAdmin("admin@example.com", "a-new-strong-password-1"))
                .thenReturn(AdminBootstrapResult.ALREADY_EXISTS);

        assertThatCode(() -> new AdminBootstrap(authService, "admin@example.com", "a-new-strong-password-1", true)
                .run(null)).doesNotThrowAnyException();
    }

    // Outside production mode the example admin password is expected; only checked in production mode
    @Test
    void outsideProductionModeTheExistingAdminIsNotCheckedForPlaceholders() {
        when(authService.bootstrapAdmin("admin@example.com", "change-me-admin-password"))
                .thenReturn(AdminBootstrapResult.ALREADY_EXISTS);

        assertThatCode(() -> new AdminBootstrap(authService, "admin@example.com", "change-me-admin-password", false)
                .run(null)).doesNotThrowAnyException();
        verify(authService, never()).anyAdminHasPassword(PlaceholderSecrets.KNOWN);
    }

    // A changed ADMIN_PASSWORD is compared with the stored one so the log can say it was NOT applied
    @Test
    void aChangedAdminPasswordIsDetectedButNotApplied() {
        when(authService.bootstrapAdmin("admin@example.com", "a-new-strong-password-1"))
                .thenReturn(AdminBootstrapResult.ALREADY_EXISTS);
        when(authService.passwordMatches("admin@example.com", "a-new-strong-password-1")).thenReturn(false);

        assertThatCode(() -> new AdminBootstrap(authService, "admin@example.com", "a-new-strong-password-1", false)
                .run(null)).doesNotThrowAnyException();
        verify(authService).passwordMatches("admin@example.com", "a-new-strong-password-1");
    }

    // Every admin is checked, not only ADMIN_EMAIL's: an old admin left behind after creating a new one, or an admin
    // on a deployment that sets no ADMIN_EMAIL at all
    @Test
    void inProductionModeAnyAdminWithAPlaceholderPasswordStopsStartupEvenWithoutAdminEmail() {
        when(authService.anyAdminHasPassword(PlaceholderSecrets.KNOWN)).thenReturn(true);

        assertThatThrownBy(() -> new AdminBootstrap(authService, "", "", true).run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("placeholder");
    }

    // Startup continues (the app is still usable), but the clash is logged as a warning
    @Test
    void keepsRunningWhenTheEmailBelongsToARegularUser() {
        when(authService.bootstrapAdmin("admin@example.com", "admin-password-123"))
                .thenReturn(AdminBootstrapResult.EMAIL_TAKEN_BY_USER);

        assertThatCode(() -> new AdminBootstrap(authService, "admin@example.com", "admin-password-123").run(null))
                .doesNotThrowAnyException();
    }
}
