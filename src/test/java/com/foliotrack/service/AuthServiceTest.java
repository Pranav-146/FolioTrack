package com.foliotrack.service;

import com.foliotrack.domain.Role;
import com.foliotrack.domain.User;
import com.foliotrack.dto.AuthResponse;
import com.foliotrack.dto.LoginRequest;
import com.foliotrack.dto.RegisterRequest;
import com.foliotrack.exception.EmailAlreadyRegisteredException;
import com.foliotrack.exception.InvalidCredentialsException;
import com.foliotrack.exception.InvalidPasswordException;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.security.TokenService;
import com.foliotrack.service.AuthService.AdminBootstrapResult;
import com.foliotrack.security.TokenService.IssuedToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// The repository and token issuer are mocks; the password encoder is a REAL BCrypt (at the lowest cost factor,
// to stay fast), so these tests prove that what gets stored is a genuine hash that verifies against the password.
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final String PASSWORD = "correct-horse-battery";
    private static final Instant EXPIRES_AT = Instant.parse("2026-12-19T10:30:00Z");

    @Mock
    private UserRepository userRepository;

    @Mock
    private TokenService tokenService;

    @Mock
    private PortfolioSnapshotRepository snapshotRepository;

    private final PasswordEncoder passwordEncoder = new BCryptPasswordEncoder(4);

    private AuthService authService;

    @BeforeEach
    void setUp() {
        authService = new AuthService(userRepository, passwordEncoder, tokenService, snapshotRepository);
    }

    // ---------- register ----------

    @Test
    void registerCreatesUserWithStartingCashUserRoleAndHashedPassword() {
        givenSaveAssignsId(7L);
        givenTokenIssued();

        authService.register(new RegisterRequest("  Dana Lee ", "  Dana@Example.COM ", PASSWORD));

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        User user = saved.getValue();
        assertThat(user.getName()).isEqualTo("Dana Lee");
        assertThat(user.getEmail()).isEqualTo("dana@example.com");
        assertThat(user.getRole()).isEqualTo(Role.USER);
        assertThat(user.getCashBalance()).isEqualByComparingTo("100000.00");
        assertThat(user.getCashBalance().scale()).isEqualTo(2);
        // A real BCrypt hash that verifies, never the password itself
        assertThat(user.getPasswordHash()).isNotEqualTo(PASSWORD).startsWith("$2");
        assertThat(passwordEncoder.matches(PASSWORD, user.getPasswordHash())).isTrue();
    }

    @Test
    void registerReturnsTokenAndUserInfo() {
        givenSaveAssignsId(7L);
        givenTokenIssued();

        AuthResponse response = authService.register(new RegisterRequest("Dana Lee", "dana@example.com", PASSWORD));

        assertThat(response.accessToken()).isEqualTo("signed.jwt.token");
        assertThat(response.tokenType()).isEqualTo("Bearer");
        assertThat(response.expiresAt()).isEqualTo(EXPIRES_AT);
        assertThat(response.user()).isEqualTo(
                new AuthResponse.UserInfo(7L, "Dana Lee", "dana@example.com", Role.USER));
    }

    // The chart starts at registration: the opening balance is the first snapshot, written in the same transaction
    // as the user row (so a user never exists without it), after the insert that assigns the id
    @Test
    void registerRecordsTheInitialSnapshotForTheNewUser() {
        givenSaveAssignsId(7L);
        givenTokenIssued();

        authService.register(new RegisterRequest("Dana", "dana@example.com", PASSWORD));

        var order = inOrder(userRepository, snapshotRepository);
        order.verify(userRepository).save(any(User.class));
        order.verify(snapshotRepository).recordFor(List.of(7L));
    }

    // Emails are compared case-insensitively, so DANA@example.com counts as already registered
    @Test
    void registerWithExistingEmailInAnyCaseThrowsAndSavesNothing() {
        when(userRepository.existsByNormalizedEmail("dana@example.com")).thenReturn(true);

        assertThatThrownBy(() -> authService.register(new RegisterRequest("Dana", "DANA@example.com", PASSWORD)))
                .isInstanceOf(EmailAlreadyRegisteredException.class);

        verify(userRepository, never()).save(any());
        verifyNoInteractions(tokenService, snapshotRepository);
    }

    // The same address typed with different case and surrounding spaces is ONE account: both normalize to a@x.com
    @Test
    void emailsDifferingOnlyInCaseAndSpacesConflict() {
        when(userRepository.existsByNormalizedEmail("a@x.com")).thenReturn(false, true);
        givenSaveAssignsId(7L);
        givenTokenIssued();

        authService.register(new RegisterRequest("First", "A@x.com", PASSWORD));

        assertThatThrownBy(() -> authService.register(new RegisterRequest("Second", " a@x.com ", PASSWORD)))
                .isInstanceOf(EmailAlreadyRegisteredException.class);
        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        assertThat(saved.getValue().getEmail()).isEqualTo("a@x.com");
    }

    // 20 four-byte emoji pass @Size(max = 72) (it counts characters) but are 80 bytes, past BCrypt's limit
    @Test
    void registerRejectsPasswordLongerThan72Bytes() {
        String emojiPassword = "\uD83D\uDE00".repeat(20);

        assertThatThrownBy(() -> authService.register(new RegisterRequest("Dana", "dana@example.com", emojiPassword)))
                .isInstanceOf(InvalidPasswordException.class)
                .hasMessageContaining("72 bytes");

        verify(userRepository, never()).save(any());
    }

    // ---------- login ----------

    @Test
    void loginWithCorrectPasswordReturnsTokenAndUserInfo() {
        User dana = givenUserWithPassword("dana@example.com", PASSWORD, Role.USER);
        when(tokenService.issue(dana)).thenReturn(new IssuedToken("signed.jwt.token", EXPIRES_AT));

        AuthResponse response = authService.login(new LoginRequest("dana@example.com", PASSWORD));

        assertThat(response.accessToken()).isEqualTo("signed.jwt.token");
        assertThat(response.user().id()).isEqualTo(7L);
        assertThat(response.user().role()).isEqualTo(Role.USER);
    }

    @Test
    void loginMatchesEmailCaseInsensitively() {
        User dana = givenUserWithPassword("dana@example.com", PASSWORD, Role.USER);
        when(tokenService.issue(dana)).thenReturn(new IssuedToken("signed.jwt.token", EXPIRES_AT));

        AuthResponse response = authService.login(new LoginRequest("  DANA@Example.com ", PASSWORD));

        assertThat(response.user().email()).isEqualTo("dana@example.com");
    }

    @Test
    void loginReportsAdminRole() {
        User admin = givenUserWithPassword("admin@example.com", PASSWORD, Role.ADMIN);
        when(tokenService.issue(admin)).thenReturn(new IssuedToken("signed.jwt.token", EXPIRES_AT));

        assertThat(authService.login(new LoginRequest("admin@example.com", PASSWORD)).user().role())
                .isEqualTo(Role.ADMIN);
    }

    @Test
    void loginWithWrongPasswordThrowsGenericError() {
        givenUserWithPassword("dana@example.com", PASSWORD, Role.USER);

        assertThatThrownBy(() -> authService.login(new LoginRequest("dana@example.com", "wrong-password")))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password");

        verifyNoInteractions(tokenService);
    }

    // Same exception and message as a wrong password: the response must not reveal which emails exist
    @Test
    void loginWithUnknownEmailThrowsTheSameGenericError() {
        when(userRepository.findByNormalizedEmail("nobody@example.com")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> authService.login(new LoginRequest("nobody@example.com", PASSWORD)))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password");

        verifyNoInteractions(tokenService);
    }

    // Seeded demo users (V2) have no password hash, so no password can ever log them in
    @Test
    void loginForSeededUserWithoutPasswordThrowsTheSameGenericError() {
        User alice = new User("Alice Johnson", "alice@example.com", new BigDecimal("100000.00"));
        when(userRepository.findByNormalizedEmail("alice@example.com")).thenReturn(Optional.of(alice));

        assertThatThrownBy(() -> authService.login(new LoginRequest("alice@example.com", PASSWORD)))
                .isInstanceOf(InvalidCredentialsException.class)
                .hasMessage("Invalid email or password");

        verifyNoInteractions(tokenService);
    }

    // ---------- logout ----------

    // One atomic UPDATE (token_version = token_version + 1), so every token issued before it stops matching
    @Test
    void logoutIncrementsTheTokenVersion() {
        authService.logout(7L);

        verify(userRepository).incrementTokenVersion(7L);
        verifyNoInteractions(tokenService);
    }

    // ---------- passwordMatches (used at startup to detect an unrotated admin password) ----------

    @Test
    void passwordMatchesChecksTheStoredHashOfTheNormalizedEmail() {
        User admin = new User("Administrator", "admin@example.com", BigDecimal.ZERO, passwordEncoder.encode(PASSWORD),
                Role.ADMIN);
        when(userRepository.findByNormalizedEmail("admin@example.com")).thenReturn(Optional.of(admin));

        assertThat(authService.passwordMatches(" Admin@Example.com ", PASSWORD)).isTrue();
        assertThat(authService.passwordMatches("admin@example.com", "something-else")).isFalse();
    }

    @Test
    void passwordMatchesIsFalseForUnknownEmailsAndAccountsWithoutAPassword() {
        when(userRepository.findByNormalizedEmail("nobody@example.com")).thenReturn(Optional.empty());
        when(userRepository.findByNormalizedEmail("alice@example.com"))
                .thenReturn(Optional.of(new User("Alice Johnson", "alice@example.com", new BigDecimal("100000.00"))));

        assertThat(authService.passwordMatches("nobody@example.com", PASSWORD)).isFalse();
        assertThat(authService.passwordMatches("alice@example.com", PASSWORD)).isFalse();
    }

    @Test
    void anyAdminHasPasswordLooksAtEveryAdminAndSkipsThoseWithoutAPassword() {
        User realAdmin = new User("Administrator", "new@example.com", BigDecimal.ZERO,
                passwordEncoder.encode("a-real-password-7Hq2"), Role.ADMIN);
        User oldAdmin = new User("Administrator", "old@example.com", BigDecimal.ZERO,
                passwordEncoder.encode("change-me-admin-password"), Role.ADMIN);
        User disabledAdmin = new User("Administrator", "gone@example.com", BigDecimal.ZERO, null, Role.ADMIN);
        when(userRepository.findByRole(Role.ADMIN)).thenReturn(List.of(realAdmin, disabledAdmin, oldAdmin));

        assertThat(authService.anyAdminHasPassword(List.of("change-me", "change-me-admin-password"))).isTrue();
        assertThat(authService.anyAdminHasPassword(List.of("change-me"))).isFalse();
    }

    // ---------- admin bootstrap ----------

    @Test
    void bootstrapAdminCreatesAdminWithZeroCashAndHashedPassword() {
        when(userRepository.findByNormalizedEmail("admin@example.com")).thenReturn(Optional.empty());
        givenSaveAssignsId(1L);

        AdminBootstrapResult result = authService.bootstrapAdmin(" Admin@Example.com ", "admin-password-123");

        assertThat(result).isEqualTo(AdminBootstrapResult.CREATED);
        // An operator account, not a trader: no portfolio history
        verify(snapshotRepository, never()).recordFor(anyList());
        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(saved.capture());
        User admin = saved.getValue();
        assertThat(admin.getEmail()).isEqualTo("admin@example.com");
        assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
        assertThat(admin.getCashBalance()).isEqualByComparingTo("0.00");
        assertThat(passwordEncoder.matches("admin-password-123", admin.getPasswordHash())).isTrue();
    }

    // Restarting the app must not create a second admin or reset the existing admin's password
    @Test
    void bootstrapAdminDoesNothingWhenAdminAlreadyExists() {
        givenUserWithPassword("admin@example.com", "original-password", Role.ADMIN);

        assertThat(authService.bootstrapAdmin("admin@example.com", "a-new-password-123"))
                .isEqualTo(AdminBootstrapResult.ALREADY_EXISTS);

        verify(userRepository, never()).save(any());
    }

    // If someone registered the admin email first, promoting that account would hand THEM admin rights
    @Test
    void bootstrapAdminNeverPromotesAnExistingUserAccount() {
        User squatter = givenUserWithPassword("admin@example.com", PASSWORD, Role.USER);

        assertThat(authService.bootstrapAdmin("admin@example.com", "admin-password-123"))
                .isEqualTo(AdminBootstrapResult.EMAIL_TAKEN_BY_USER);

        assertThat(squatter.getRole()).isEqualTo(Role.USER);
        verify(userRepository, never()).save(any());
    }

    // ---------- helpers ----------

    // Stands in for the database assigning the identity column on insert
    private void givenSaveAssignsId(long id) {
        when(userRepository.save(any(User.class))).thenAnswer(invocation -> {
            User user = invocation.getArgument(0);
            ReflectionTestUtils.setField(user, "id", id);
            return user;
        });
    }

    private void givenTokenIssued() {
        when(tokenService.issue(any(User.class))).thenReturn(new IssuedToken("signed.jwt.token", EXPIRES_AT));
    }

    private User givenUserWithPassword(String email, String password, Role role) {
        User user = new User("Some User", email, new BigDecimal("100000.00"), passwordEncoder.encode(password), role);
        ReflectionTestUtils.setField(user, "id", 7L);
        when(userRepository.findByNormalizedEmail(email)).thenReturn(Optional.of(user));
        return user;
    }
}
