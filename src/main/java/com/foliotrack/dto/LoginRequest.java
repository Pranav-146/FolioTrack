package com.foliotrack.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// No @Email or password-strength rules here: login only checks that the credentials match an account.
// Telling the caller "that's not a valid email" adds nothing. The size caps stop huge bodies from
// reaching the password hasher.
public record LoginRequest(
        @NotBlank @Size(max = 255) String email,
        @NotBlank @Size(max = 72) String password) {

    // Same trimming as RegisterRequest, so the value checked and rate-limited is the one that was registered
    public LoginRequest {
        email = email == null ? null : email.strip();
    }
}
