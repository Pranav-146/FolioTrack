package com.foliotrack.dto;

import com.foliotrack.domain.Role;

import java.time.Instant;

// Returned by register and login. expiresAt lets a client log out at the right moment instead of finding out
// with a 401. The user block saves a round trip to show "logged in as ..." right after login.
public record AuthResponse(
        String accessToken,
        String tokenType,
        Instant expiresAt,
        UserInfo user) {

    public record UserInfo(Long id, String name, String email, Role role) {
    }
}
