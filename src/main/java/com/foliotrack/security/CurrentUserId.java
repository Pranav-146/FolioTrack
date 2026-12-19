package com.foliotrack.security;

import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

// Injects the logged-in user's id into a controller parameter: `@CurrentUserId Long userId`.
//
// The principal is the validated Jwt, and its subject ("sub") is the user id that TokenService wrote. Because
// this is the ONLY way /api/me endpoints learn who the caller is, no path, query or body value can select
// another user. hidden = true keeps it out of the Swagger parameters: clients never send it.
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Parameter(hidden = true)
@AuthenticationPrincipal(expression = "T(java.lang.Long).valueOf(subject)")
public @interface CurrentUserId {
}
