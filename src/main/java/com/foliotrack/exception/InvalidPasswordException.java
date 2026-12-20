package com.foliotrack.exception;

// A password Bean Validation can't catch: @Size counts characters, but BCrypt's 72-byte limit counts UTF-8
// bytes, and one emoji is 4 bytes. GlobalExceptionHandler maps it to 400.
public class InvalidPasswordException extends RuntimeException {

    public InvalidPasswordException(String message) {
        super(message);
    }
}
