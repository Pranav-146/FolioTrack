package com.foliotrack.repository;

import com.foliotrack.domain.Role;

// The two columns every authenticated request is checked against: is the token's version still current, and
// does its role match the account's? Loaded instead of the whole User to keep that per-request query small.
public record UserTokenState(int tokenVersion, Role role) {
}
