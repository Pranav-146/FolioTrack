package com.foliotrack.security;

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

    // Startup continues (the app is still usable), but the clash is logged as a warning
    @Test
    void keepsRunningWhenTheEmailBelongsToARegularUser() {
        when(authService.bootstrapAdmin("admin@example.com", "admin-password-123"))
                .thenReturn(AdminBootstrapResult.EMAIL_TAKEN_BY_USER);

        assertThatCode(() -> new AdminBootstrap(authService, "admin@example.com", "admin-password-123").run(null))
                .doesNotThrowAnyException();
    }
}
