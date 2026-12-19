package com.foliotrack.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// Sizes match the users columns (name VARCHAR(100), email VARCHAR(255)), so bad input is a 400, never a DB error.
// Password: at least 8 characters; at most 72 because BCrypt ignores everything past 72 bytes, and silently
// accepting a longer password would mean two different passwords hash the same.
public record RegisterRequest(
        @NotBlank @Size(max = 100) String name,
        @NotBlank @Email @Size(max = 255) String email,
        @NotBlank @Size(min = 8, max = 72) String password) {
}
