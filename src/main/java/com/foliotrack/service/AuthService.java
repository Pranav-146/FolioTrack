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
import com.foliotrack.security.TokenService.IssuedToken;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

@Service
public class AuthService {

    // Every new account starts with the same simulated cash (SPEC addendum)
    static final BigDecimal STARTING_CASH = new BigDecimal("100000.00");
    private static final BigDecimal ADMIN_STARTING_CASH = new BigDecimal("0.00");
    private static final int BCRYPT_MAX_BYTES = 72;

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokenService;
    private final PortfolioSnapshotRepository snapshotRepository;
    // A real hash of a throwaway value. When the email is unknown, login still checks the password against this,
    // so an unknown email takes as long as a wrong password. Otherwise response timing would reveal which
    // emails have accounts, even though the error message is the same.
    private final String dummyHash;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, TokenService tokenService,
                       PortfolioSnapshotRepository snapshotRepository) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.snapshotRepository = snapshotRepository;
        this.dummyHash = passwordEncoder.encode("timing-equaliser-not-a-real-password");
    }

    // The existence check gives a clear 409 in the normal case. Two registrations racing with the same email can
    // both pass it; V4's unique index on lower(email) then rejects the second insert (a 409 from the global handler).
    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (request.password().getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            throw new InvalidPasswordException("Password must be at most " + BCRYPT_MAX_BYTES
                    + " bytes; some characters, such as emoji, take up to 4 bytes each");
        }
        String email = normalizeEmail(request.email());
        if (userRepository.existsByNormalizedEmail(email)) {
            throw new EmailAlreadyRegisteredException();
        }
        User user = userRepository.save(new User(request.name().trim(), email, STARTING_CASH,
                passwordEncoder.encode(request.password()), Role.USER));
        // The performance chart starts here: the opening balance, in the same transaction as the account, so a
        // user never exists without it. (Accounts from before snapshots existed get no invented history.)
        snapshotRepository.recordFor(List.of(user.getId()));
        return toResponse(user);
    }

    // Every failure path throws the same exception with the same message, and takes about the same time.
    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        User user = userRepository.findByNormalizedEmail(normalizeEmail(request.email())).orElse(null);
        String storedHash = user == null ? null : user.getPasswordHash();
        if (storedHash == null) {
            // Unknown email, or a seeded demo user with no password: burn the same BCrypt time, then fail
            passwordEncoder.matches(request.password(), dummyHash);
            throw new InvalidCredentialsException();
        }
        if (!passwordEncoder.matches(request.password(), storedHash)) {
            throw new InvalidCredentialsException();
        }
        return toResponse(user);
    }

    // Revokes every token this user holds, on every device: their token_version no longer matches the database.
    // See TokenStateAuthenticationConverter for the check, and the README for the trade-off against a denylist.
    @Transactional
    public void logout(long userId) {
        userRepository.incrementTokenVersion(userId);
    }

    public enum AdminBootstrapResult { CREATED, ALREADY_EXISTS, EMAIL_TAKEN_BY_USER }

    // Called once at startup by AdminBootstrap. Idempotent: an existing account is never changed, so a restart
    // doesn't reset the admin's password, and an ordinary account that already uses this email is NOT promoted.
    // (Otherwise anyone who registered the admin email first would become admin.)
    // The admin starts with 0.00 cash: it is an operator account for moving prices, not a trading account.
    @Transactional
    public AdminBootstrapResult bootstrapAdmin(String email, String password) {
        String normalized = normalizeEmail(email);
        User existing = userRepository.findByNormalizedEmail(normalized).orElse(null);
        if (existing != null) {
            return existing.getRole() == Role.ADMIN ? AdminBootstrapResult.ALREADY_EXISTS
                    : AdminBootstrapResult.EMAIL_TAKEN_BY_USER;
        }
        userRepository.save(new User("Administrator", normalized, ADMIN_STARTING_CASH, passwordEncoder.encode(password),
                Role.ADMIN));
        return AdminBootstrapResult.CREATED;
    }

    // Whether this account's stored password is rawPassword. False for an unknown email and for an account with no
    // password (the seeded demo users). Used at startup only, to tell whether ADMIN_PASSWORD (or a placeholder) is
    // what an existing admin really has: bootstrapAdmin never changes an existing account's password.
    @Transactional(readOnly = true)
    public boolean passwordMatches(String email, String rawPassword) {
        return userRepository.findByNormalizedEmail(normalizeEmail(email))
                .map(User::getPasswordHash)
                .filter(hash -> hash != null && passwordEncoder.matches(rawPassword, hash))
                .isPresent();
    }

    // Whether ANY admin account's stored password is one of the candidates (production mode's startup check for
    // placeholder passwords: it covers every admin, not only the one named by ADMIN_EMAIL)
    @Transactional(readOnly = true)
    public boolean anyAdminHasPassword(List<String> candidates) {
        return userRepository.findByRole(Role.ADMIN).stream()
                .map(User::getPasswordHash)
                .filter(Objects::nonNull)
                .anyMatch(hash -> candidates.stream().anyMatch(candidate -> passwordEncoder.matches(candidate, hash)));
    }

    // Emails are case-insensitive in practice, so they are stored and looked up trimmed and lower-cased (V5's CHECK
    // makes the database insist on the same form). Public so the login rate limiter keys on the same value.
    // Locale.ROOT: in a Turkish locale "I".toLowerCase() is a dotless i, which would break the comparison.
    public static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private AuthResponse toResponse(User user) {
        IssuedToken token = tokenService.issue(user);
        return new AuthResponse(token.value(), "Bearer", token.expiresAt(),
                new AuthResponse.UserInfo(user.getId(), user.getName(), user.getEmail(), user.getRole()));
    }
}
