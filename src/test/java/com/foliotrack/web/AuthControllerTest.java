package com.foliotrack.web;

import com.foliotrack.domain.Role;
import com.foliotrack.dto.AuthResponse;
import com.foliotrack.dto.LoginRequest;
import com.foliotrack.dto.RegisterRequest;
import com.foliotrack.exception.EmailAlreadyRegisteredException;
import com.foliotrack.exception.InvalidCredentialsException;
import com.foliotrack.exception.InvalidPasswordException;
import com.foliotrack.exception.RateLimitExceededException;
import com.foliotrack.security.AuthRateLimiter;
import com.foliotrack.service.AuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;

import static com.foliotrack.web.ApiErrorMatchers.apiError;
import static com.foliotrack.web.ApiErrorMatchers.apiErrorWithoutFieldErrors;
import static com.foliotrack.web.AuthenticatedUsers.user;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebLayerTest(AuthController.class)
class AuthControllerTest {

    private static final String REGISTER_URL = "/api/auth/register";
    private static final String LOGIN_URL = "/api/auth/login";
    private static final String LOGOUT_URL = "/api/auth/logout";
    private static final AuthResponse DANA = new AuthResponse("signed.jwt.token", "Bearer",
            Instant.parse("2026-12-19T10:30:00Z"), new AuthResponse.UserInfo(7L, "Dana Lee", "dana@example.com", Role.USER));

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    // A mock that allows everything unless a test makes it throw
    @MockitoBean
    private AuthRateLimiter rateLimiter;

    // ---------- register ----------

    @Test
    void registerReturns201WithTokenAndUser() throws Exception {
        when(authService.register(any())).thenReturn(DANA);

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana Lee\", \"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accessToken").value("signed.jwt.token"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresAt").value("2026-12-19T10:30:00Z"))
                .andExpect(jsonPath("$.user.id").value(7))
                .andExpect(jsonPath("$.user.email").value("dana@example.com"))
                .andExpect(jsonPath("$.user.role").value("USER"))
                // Never echo the password or its hash
                .andExpect(jsonPath("$.user.password").doesNotExist())
                .andExpect(jsonPath("$.user.passwordHash").doesNotExist());

        verify(authService).register(new RegisterRequest("Dana Lee", "dana@example.com", "correct-horse"));
    }

    // A client can't choose its own role or starting cash: unknown fields are ignored, and the service sets both
    @Test
    void registerIgnoresClientSuppliedRoleAndCash() throws Exception {
        when(authService.register(any())).thenReturn(DANA);

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana Lee\", \"email\": \"dana@example.com\", \"password\": \"correct-horse\","
                                + " \"role\": \"ADMIN\", \"cashBalance\": 99999999}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.user.role").value("USER"));

        verify(authService).register(new RegisterRequest("Dana Lee", "dana@example.com", "correct-horse"));
    }

    @Test
    void registerWithEmptyBodyListsEveryField() throws Exception {
        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, REGISTER_URL))
                .andExpect(jsonPath("$.fieldErrors[*].field").value(containsInAnyOrder("name", "email", "password")));

        verifyNoInteractions(authService);
    }

    @Test
    void registerWithInvalidEmailAndShortPasswordIs400() throws Exception {
        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana\", \"email\": \"not-an-email\", \"password\": \"short\"}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, REGISTER_URL))
                .andExpect(jsonPath("$.fieldErrors[*].field").value(containsInAnyOrder("email", "password")));

        verifyNoInteractions(authService);
    }

    @Test
    void registerWithPasswordOver72CharactersIs400() throws Exception {
        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana\", \"email\": \"dana@example.com\", \"password\": \""
                                + "a".repeat(73) + "\"}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, REGISTER_URL))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("password"));
    }

    @Test
    void registerWithPasswordOver72BytesIs400() throws Exception {
        when(authService.register(any())).thenThrow(new InvalidPasswordException("Password must be at most 72 bytes"));

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana\", \"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_REQUEST, REGISTER_URL))
                .andExpect(jsonPath("$.message").value("Password must be at most 72 bytes"));
    }

    @Test
    void registerWithTakenEmailIs409() throws Exception {
        when(authService.register(any())).thenThrow(new EmailAlreadyRegisteredException());

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana\", \"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.CONFLICT, REGISTER_URL))
                .andExpect(jsonPath("$.message").value("An account with this email already exists"));
    }

    // ---------- login ----------

    @Test
    void loginReturns200WithToken() throws Exception {
        when(authService.login(any())).thenReturn(DANA);

        mockMvc.perform(post(LOGIN_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").value("signed.jwt.token"))
                .andExpect(jsonPath("$.user.name").value("Dana Lee"));

        verify(authService).login(new LoginRequest("dana@example.com", "correct-horse"));
    }

    // One message for unknown email, wrong password and password-less accounts alike (no user enumeration)
    @Test
    void failedLoginIs401WithGenericMessage() throws Exception {
        when(authService.login(any())).thenThrow(new InvalidCredentialsException());

        mockMvc.perform(post(LOGIN_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"alice@example.com\", \"password\": \"anything-at-all\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, LOGIN_URL))
                .andExpect(jsonPath("$.message").value("Invalid email or password"));
    }

    @Test
    void loginWithBlankFieldsIs400() throws Exception {
        mockMvc.perform(post(LOGIN_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"\", \"password\": \"\"}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, LOGIN_URL))
                .andExpect(jsonPath("$.fieldErrors[*].field").value(containsInAnyOrder("email", "password")));

        verifyNoInteractions(authService);
    }

    // Leading/trailing spaces are stripped before validation, so a pasted " Dana@Example.com " is a valid email
    @Test
    void registerTrimsTheEmailBeforeValidating() throws Exception {
        when(authService.register(any())).thenReturn(DANA);

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana Lee\", \"email\": \"  Dana@Example.com \", \"password\": \"correct-horse\"}"))
                .andExpect(status().isCreated());

        verify(authService).register(new RegisterRequest("Dana Lee", "Dana@Example.com", "correct-horse"));
    }

    // ---------- rate limiting ----------

    @Test
    void loginIsRateLimitedByClientIpAndEmail() throws Exception {
        when(authService.login(any())).thenReturn(DANA);

        mockMvc.perform(post(LOGIN_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isOk());

        // MockMvc's default client address
        verify(rateLimiter).checkLogin("127.0.0.1", "dana@example.com");
    }

    @Test
    void loginOverTheLimitIs429WithRetryAfterAndNeverChecksThePassword() throws Exception {
        doThrow(new RateLimitExceededException(Duration.ofSeconds(42))).when(rateLimiter).checkLogin(any(), any());

        mockMvc.perform(post(LOGIN_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.TOO_MANY_REQUESTS, LOGIN_URL))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "42"))
                .andExpect(jsonPath("$.message").value("Too many attempts. Try again in 42 seconds."));

        verifyNoInteractions(authService);
    }

    @Test
    void registerOverTheLimitIs429() throws Exception {
        doThrow(new RateLimitExceededException(Duration.ofMillis(1500))).when(rateLimiter).checkRegister("127.0.0.1");

        mockMvc.perform(post(REGISTER_URL).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"Dana\", \"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.TOO_MANY_REQUESTS, REGISTER_URL))
                // Rounded UP to whole seconds: retrying after 1 s would still be refused
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "2"));

        verifyNoInteractions(authService);
    }

    // ---------- logout ----------

    @Test
    void logoutRevokesTheCallersTokensAndReturns204() throws Exception {
        mockMvc.perform(post(LOGOUT_URL).with(user(7)))
                .andExpect(status().isNoContent());

        verify(authService).logout(7L);
    }

    @Test
    void logoutWithoutTokenIs401() throws Exception {
        mockMvc.perform(post(LOGOUT_URL))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, LOGOUT_URL));

        verifyNoInteractions(authService);
    }
}
