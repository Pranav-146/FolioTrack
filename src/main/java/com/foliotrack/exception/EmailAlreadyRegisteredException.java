package com.foliotrack.exception;

// Registration with an email that already has an account. GlobalExceptionHandler maps it to 409.
public class EmailAlreadyRegisteredException extends RuntimeException {

    public EmailAlreadyRegisteredException() {
        super("An account with this email already exists");
    }
}
