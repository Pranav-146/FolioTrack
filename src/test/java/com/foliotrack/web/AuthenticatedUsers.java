package com.foliotrack.web;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

// Puts an already-validated JWT principal on a MockMvc request, the way the resource-server filter would after
// checking a real token. Controller tests use these; SecurityConfigTest sends real signed tokens instead.
final class AuthenticatedUsers {

    private AuthenticatedUsers() {
    }

    static RequestPostProcessor user(long id) {
        return jwt().jwt(token -> token.subject(String.valueOf(id)).claim("role", "USER"))
                .authorities(new SimpleGrantedAuthority("ROLE_USER"));
    }

    static RequestPostProcessor admin(long id) {
        return jwt().jwt(token -> token.subject(String.valueOf(id)).claim("role", "ADMIN"))
                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
    }
}
