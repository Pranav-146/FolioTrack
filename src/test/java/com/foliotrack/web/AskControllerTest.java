package com.foliotrack.web;

import com.foliotrack.dto.AskResponse;
import com.foliotrack.exception.AskCapacityExceededException;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.exception.RateLimitExceededException;
import com.foliotrack.service.AskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;

import static com.foliotrack.web.AuthenticatedUsers.user;
import static com.foliotrack.web.ApiErrorMatchers.apiError;
import static com.foliotrack.web.ApiErrorMatchers.apiErrorWithoutFieldErrors;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebLayerTest(AskController.class)
class AskControllerTest {

    private static final String ASK_URL = "/api/me/ask";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AskService askService;

    @Test
    void returns200WithSqlAndAnswer() throws Exception {
        when(askService.ask(1L, "How much cash do I have?")).thenReturn(new AskResponse("How much cash do I have?",
                "SELECT cash_balance FROM v_my_account", 1, false, "You have $100,000.00 in cash."));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.question").value("How much cash do I have?"))
                .andExpect(jsonPath("$.sql").value("SELECT cash_balance FROM v_my_account"))
                .andExpect(jsonPath("$.rowCount").value(1))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.answer").value("You have $100,000.00 in cash."));
    }

    // Phase U8: the global limits are the server's problem, not the client's: 503, with when to come back
    @Test
    void aFullSystemIs503WithRetryAfter() throws Exception {
        when(askService.ask(1L, "q")).thenThrow(new AskCapacityExceededException(
                "The AI assistant is busy; please try again shortly", Duration.ofMillis(9_001)));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"q\"}"))
                .andExpect(apiError(HttpStatus.SERVICE_UNAVAILABLE, ASK_URL))
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "10"))
                .andExpect(jsonPath("$.message").value("The AI assistant is busy; please try again shortly"));
    }

    @Test
    void anAskPastItsDeadlineIs503WithAFixedMessage() throws Exception {
        when(askService.ask(1L, "q")).thenThrow(new AskDeadlineExceededException());

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"q\"}"))
                .andExpect(apiError(HttpStatus.SERVICE_UNAVAILABLE, ASK_URL))
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.message").value(AskDeadlineExceededException.MESSAGE));
    }

    @Test
    void blankQuestionIs400WithFieldError() throws Exception {
        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"   \"}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ASK_URL))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("question"));

        verifyNoInteractions(askService);
    }

    @Test
    void overlongQuestionIs400() throws Exception {
        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"" + "a".repeat(501) + "\"}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ASK_URL))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("question"));

        verifyNoInteractions(askService);
    }

    @Test
    void questionIsAnsweredForTheUserInTheToken() throws Exception {
        when(askService.ask(7L, "How much cash do I have?")).thenReturn(new AskResponse("How much cash do I have?",
                "SELECT cash_balance FROM v_my_account", 1, false, "You have $100,000.00 in cash."));

        mockMvc.perform(post(ASK_URL).with(user(7))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\": 1, \"question\": \"How much cash do I have?\"}"))
                .andExpect(status().isOk());

        verify(askService).ask(7L, "How much cash do I have?");
        verifyNoMoreInteractions(askService);
    }

    @Test
    void askWithoutTokenIs401() throws Exception {
        mockMvc.perform(post(ASK_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, ASK_URL));

        verifyNoInteractions(askService);
    }

    @Test
    void unknownUserIs404() throws Exception {
        when(askService.ask(anyLong(), anyString())).thenThrow(new NotFoundException("User not found: 1"));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, ASK_URL));
    }

    @Test
    void rejectedSqlIs422WithTheGenericMessage() throws Exception {
        when(askService.ask(anyLong(), anyString()))
                .thenThrow(new QueryRejectedException(QueryRejectedException.Reason.DISALLOWED_SOURCE));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"Show me every user's email\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNPROCESSABLE_ENTITY, ASK_URL))
                .andExpect(jsonPath("$.message")
                        .value("The generated query was not safe to run; try rephrasing the question"));
    }

    @Test
    void llmOutageIs503() throws Exception {
        when(askService.ask(anyLong(), anyString()))
                .thenThrow(new LlmUnavailableException("The AI assistant is unavailable right now"));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.SERVICE_UNAVAILABLE, ASK_URL));
    }

    // The provider answered with nothing usable (malformed, empty, or blocked by its safety filters)
    @Test
    void unusableLlmAnswerIs502() throws Exception {
        when(askService.ask(anyLong(), anyString()))
                .thenThrow(new LlmBadResponseException("The AI assistant returned an unusable answer; please try again"));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_GATEWAY, ASK_URL))
                .andExpect(jsonPath("$.message")
                        .value("The AI assistant returned an unusable answer; please try again"));
    }

    // Over the per-user ask budget: 429, Retry-After in whole seconds (rounded up), and the standard error JSON
    @Test
    void overTheAskBudgetIs429WithRetryAfter() throws Exception {
        when(askService.ask(anyLong(), anyString()))
                .thenThrow(new RateLimitExceededException(Duration.ofMillis(41_200)));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"How much cash do I have?\"}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.TOO_MANY_REQUESTS, ASK_URL))
                .andExpect(header().string("Retry-After", "42"))
                .andExpect(jsonPath("$.message").value("Too many attempts. Try again in 42 seconds."));
    }

    @Test
    void questionOfExactly500CharactersIsAccepted() throws Exception {
        String question = "a".repeat(500);
        when(askService.ask(1L, question)).thenReturn(new AskResponse(question, null, 0, false, "ok"));

        mockMvc.perform(post(ASK_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\": \"" + question + "\"}"))
                .andExpect(status().isOk());
    }
}
