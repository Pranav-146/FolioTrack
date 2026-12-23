package com.foliotrack.llm;

import java.time.Duration;

// The rest of the app only knows "text in, text out". The provider (Gemini today) is an implementation detail
// picked by configuration, and tests replace this interface with a Mockito mock instead of calling a real API.
public interface LlmClient {

    /**
     * Sends one prompt and returns the model's text reply, within timeBudget: every attempt, retries and pauses
     * included, ends by then.
     *
     * @param timeBudget what is left of the ask's overall deadline
     * @throws com.foliotrack.exception.LlmUnavailableException if the provider can't be reached, times out or refuses
     * @throws com.foliotrack.exception.LlmBadResponseException if it answers with nothing usable (malformed, empty,
     *                                                          or blocked by its safety filters)
     * @throws com.foliotrack.exception.AskDeadlineExceededException if the budget runs out, or is under one second
     */
    String complete(String systemPrompt, String userMessage, Duration timeBudget);
}
