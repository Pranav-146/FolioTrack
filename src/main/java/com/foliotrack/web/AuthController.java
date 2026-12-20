package com.foliotrack.web;

import com.foliotrack.FolioTrackApplication;
import com.foliotrack.dto.AuthResponse;
import com.foliotrack.dto.LoginRequest;
import com.foliotrack.dto.RegisterRequest;
import com.foliotrack.security.AuthRateLimiter;
import com.foliotrack.security.CurrentUserId;
import com.foliotrack.service.AuthService;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

// Register and login are public (see SecurityConfig); an empty @SecurityRequirements tells Swagger they need no
// token. Logout is the exception and declares its own requirement.
//
// Both public endpoints are rate limited (AuthRateLimiter) BEFORE any work is done, so a client over its budget
// gets a 429 without costing a BCrypt hash. Bodies failing @Valid never reach the method and aren't counted.
@RestController
@RequestMapping("/api/auth")
@SecurityRequirements
public class AuthController {

    private final AuthService authService;
    private final AuthRateLimiter rateLimiter;

    public AuthController(AuthService authService, AuthRateLimiter rateLimiter) {
        this.authService = authService;
        this.rateLimiter = rateLimiter;
    }

    // 201: an account was created. It also returns a token, so the client is logged in straight away.
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthResponse register(@Valid @RequestBody RegisterRequest request, HttpServletRequest http) {
        rateLimiter.checkRegister(http.getRemoteAddr());
        return authService.register(request);
    }

    // POST, not GET: credentials belong in the body, never in a URL where they would end up in logs and history
    @PostMapping("/login")
    public AuthResponse login(@Valid @RequestBody LoginRequest request, HttpServletRequest http) {
        rateLimiter.checkLogin(http.getRemoteAddr(), request.email());
        return authService.login(request);
    }

    // Revokes ALL of the caller's tokens (every device), not just this one: see AuthService.logout.
    // 204: done, nothing to return. The client should also drop its copy of the token.
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = FolioTrackApplication.BEARER_SCHEME)
    public void logout(@CurrentUserId Long userId) {
        authService.logout(userId);
    }
}
