package com.foliotrack.exception;

// The LLM provider answered, but with nothing usable: a body that isn't the expected JSON, no candidates, empty
// text, or a prompt or reply blocked by the provider's safety filters. Mapped to 502 Bad Gateway: we reached the
// upstream service and it gave us a bad response (unlike LlmUnavailableException, where it couldn't be reached or
// refused to work: 503). The message is a fixed string; the provider's body is never included.
public class LlmBadResponseException extends RuntimeException {

    public LlmBadResponseException(String message) {
        super(message);
    }
}
