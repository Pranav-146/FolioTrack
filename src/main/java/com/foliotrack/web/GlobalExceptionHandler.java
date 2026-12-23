package com.foliotrack.web;

import com.foliotrack.dto.ApiError;
import com.foliotrack.dto.ApiError.FieldViolation;
import com.foliotrack.exception.EmailAlreadyRegisteredException;
import com.foliotrack.exception.IdempotencyKeyConflictException;
import com.foliotrack.exception.InvalidCredentialsException;
import com.foliotrack.exception.InvalidOrderException;
import com.foliotrack.exception.InvalidPasswordException;
import com.foliotrack.exception.InvalidRequestException;
import com.foliotrack.exception.AskCapacityExceededException;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.exception.RateLimitExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.util.List;

// @RestControllerAdvice applies these handlers to every controller, so error handling lives in one place
// instead of try/catch in each endpoint. Extending ResponseEntityExceptionHandler means Spring MVC's own
// errors (malformed JSON, wrong type in a path variable, unknown URL, unsupported method...) keep their
// correct status codes; we only override how the body looks, so every error has the same ApiError shape.
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<Object> handleNotFound(NotFoundException ex, WebRequest request) {
        return build(HttpStatus.NOT_FOUND, ex.getMessage(), request, List.of());
    }

    @ExceptionHandler(InvalidOrderException.class)
    public ResponseEntity<Object> handleInvalidOrder(InvalidOrderException ex, WebRequest request) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage(), request, List.of());
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<Object> handleInvalidRequest(InvalidRequestException ex, WebRequest request) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage(), request, List.of());
    }

    // The Idempotency-Key names a different order. 422, not 409: nothing is in conflict with the current state of a
    // resource; the request itself is unprocessable as sent (the IETF Idempotency-Key draft uses 422 for this too).
    @ExceptionHandler(IdempotencyKeyConflictException.class)
    public ResponseEntity<Object> handleIdempotencyKeyConflict(IdempotencyKeyConflictException ex, WebRequest request) {
        return build(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage(), request, List.of());
    }

    // Failed login. The exception's message is the same for every cause, so it can be returned as-is.
    // No WWW-Authenticate header: this is a wrong username/password, not a missing or bad token.
    @ExceptionHandler(InvalidCredentialsException.class)
    public ResponseEntity<Object> handleInvalidCredentials(InvalidCredentialsException ex, WebRequest request) {
        return build(HttpStatus.UNAUTHORIZED, ex.getMessage(), request, List.of());
    }

    @ExceptionHandler(EmailAlreadyRegisteredException.class)
    public ResponseEntity<Object> handleEmailTaken(EmailAlreadyRegisteredException ex, WebRequest request) {
        return build(HttpStatus.CONFLICT, ex.getMessage(), request, List.of());
    }

    @ExceptionHandler(InvalidPasswordException.class)
    public ResponseEntity<Object> handleInvalidPassword(InvalidPasswordException ex, WebRequest request) {
        return build(HttpStatus.BAD_REQUEST, ex.getMessage(), request, List.of());
    }

    // 429 plus Retry-After (whole seconds, rounded up, so retrying at that moment succeeds). The body says only
    // "too many attempts", never which budget ran out, so it can't be used to learn whether an email exists.
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Object> handleRateLimited(RateLimitExceededException ex, WebRequest request) {
        long seconds = Math.max(1, (ex.getRetryAfter().toMillis() + 999) / 1000);
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
                .body(apiError(HttpStatus.TOO_MANY_REQUESTS,
                        "Too many attempts. Try again in " + seconds + " seconds.", request, List.of()));
    }

    // The request was valid, but the SQL generated for it was refused or failed, so it can't be answered.
    // The message is one of QueryRejectedException's fixed, generic texts: never the rule, the SQL or a DB error.
    @ExceptionHandler(QueryRejectedException.class)
    public ResponseEntity<Object> handleQueryRejected(QueryRejectedException ex, WebRequest request) {
        return build(HttpStatus.UNPROCESSABLE_ENTITY, ex.getMessage(), request, List.of());
    }

    // The LLM provider is down, timed out, rate limiting, or not configured: a dependency problem, not the client's
    // fault. The message is a fixed string (see GeminiLlmClient), never the provider's response.
    @ExceptionHandler(LlmUnavailableException.class)
    public ResponseEntity<Object> handleLlmUnavailable(LlmUnavailableException ex, WebRequest request) {
        return build(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), request, List.of());
    }

    // /api/me/ask is at its global limit (asks running at once, or the daily budget for all users): the server's
    // capacity, not the client's request, so 503, with Retry-After rounded up like the 429 above
    @ExceptionHandler(AskCapacityExceededException.class)
    public ResponseEntity<Object> handleAskCapacity(AskCapacityExceededException ex, WebRequest request) {
        long seconds = Math.max(1, (ex.getRetryAfter().toMillis() + 999) / 1000);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
                .body(apiError(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), request, List.of()));
    }

    // One ask ran out of its overall time. 503 like an LLM timeout; the fixed message names no step.
    @ExceptionHandler(AskDeadlineExceededException.class)
    public ResponseEntity<Object> handleAskDeadline(AskDeadlineExceededException ex, WebRequest request) {
        return build(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), request, List.of());
    }

    // The LLM provider answered, but with nothing usable (malformed, empty, or blocked by its safety filters):
    // 502 Bad Gateway, the upstream gave us a bad response
    @ExceptionHandler(LlmBadResponseException.class)
    public ResponseEntity<Object> handleLlmBadResponse(LlmBadResponseException ex, WebRequest request) {
        return build(HttpStatus.BAD_GATEWAY, ex.getMessage(), request, List.of());
    }

    // A DB constraint (CHECK, UNIQUE, FK, numeric range) refused the write. The transaction has rolled back,
    // so we say nothing was saved. The SQL detail is logged, never sent to the client.
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<Object> handleDataIntegrity(DataIntegrityViolationException ex, WebRequest request) {
        log.warn("Data integrity violation: {}", ex.getMostSpecificCause().getMessage());
        return build(HttpStatus.CONFLICT, "Request violates a data constraint; no changes were saved", request, List.of());
    }

    // Safety net: anything unexpected becomes a generic 500 without leaking a stack trace to the client
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, WebRequest request) {
        log.error("Unhandled exception", ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred", request, List.of());
    }

    // @Valid @RequestBody failures: report every invalid field, not just the first
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        List<FieldViolation> violations = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new FieldViolation(error.getField(), error.getDefaultMessage()))
                .toList();
        return build(status, "Validation failed", request, violations);
    }

    // Constraint failures on @RequestParam / @PathVariable, e.g. size=500 on the history endpoints
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
                                                                            HttpHeaders headers, HttpStatusCode status,
                                                                            WebRequest request) {
        List<FieldViolation> violations = ex.getParameterValidationResults().stream()
                .flatMap(result -> result.getResolvableErrors().stream()
                        .map(error -> new FieldViolation(result.getMethodParameter().getParameterName(),
                                error.getDefaultMessage())))
                .toList();
        return build(status, "Validation failed", request, violations);
    }

    // Invalid JSON, or a value Jackson can't convert (e.g. "side": "HOLD"). The default text, "Failed to read
    // request", doesn't tell the client what to fix; the exception's own message would leak Java class names.
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex, HttpHeaders headers,
                                                                  HttpStatusCode status, WebRequest request) {
        return build(status, "Request body is missing or malformed: check JSON syntax and field values "
                + "(e.g. side must be BUY or SELL)", request, List.of());
    }

    // Every other Spring MVC exception funnels through here. The base class passes a ProblemDetail
    // whose "detail" is a client-safe description (e.g. "Failed to read request"), which we reuse.
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode status, WebRequest request) {
        String message = body instanceof ProblemDetail problem && problem.getDetail() != null
                ? problem.getDetail()
                : HttpStatus.valueOf(status.value()).getReasonPhrase();
        // Keep headers the base class set, e.g. "Allow" on a 405
        return ResponseEntity.status(status).headers(headers).body(apiError(status, message, request, List.of()));
    }

    private static ResponseEntity<Object> build(HttpStatusCode status, String message, WebRequest request,
                                                List<FieldViolation> fieldErrors) {
        return ResponseEntity.status(status).body(apiError(status, message, request, fieldErrors));
    }

    private static ApiError apiError(HttpStatusCode status, String message, WebRequest request,
                                     List<FieldViolation> fieldErrors) {
        return ApiError.of(HttpStatus.valueOf(status.value()), message,
                ((ServletWebRequest) request).getRequest().getRequestURI(), fieldErrors);
    }
}
