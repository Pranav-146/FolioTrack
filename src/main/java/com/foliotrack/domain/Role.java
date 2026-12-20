package com.foliotrack.domain;

// Stored as text (CHECK role IN ('USER', 'ADMIN') in V4) and carried in the JWT's "role" claim.
// Spring Security sees it as the authority ROLE_USER / ROLE_ADMIN.
public enum Role {
    USER,
    ADMIN
}
