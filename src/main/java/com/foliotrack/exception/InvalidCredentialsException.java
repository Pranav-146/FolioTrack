package com.foliotrack.exception;

// Failed login. There is deliberately one message for every cause (no such email, wrong password, an account
// with no password such as a seeded demo user), so the response can't be used to find out which emails exist.
// GlobalExceptionHandler maps it to 401.
public class InvalidCredentialsException extends RuntimeException {

    public static final String MESSAGE = "Invalid email or password";

    public InvalidCredentialsException() {
        super(MESSAGE);
    }
}
