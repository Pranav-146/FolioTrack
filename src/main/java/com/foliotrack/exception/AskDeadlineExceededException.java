package com.foliotrack.exception;

// One ask ran out of its overall time (foliotrack.ask-limits.deadline): the LLM calls, their retries and the query
// together took too long, or too little time was left to start the next step. Mapped to 503. The message is fixed:
// it says nothing about which step was slow.
public class AskDeadlineExceededException extends RuntimeException {

    public static final String MESSAGE = "Answering took too long; please try again later";

    public AskDeadlineExceededException() {
        super(MESSAGE);
    }
}
