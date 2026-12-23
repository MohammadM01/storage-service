package com.objectstorage.common.exception;

import com.objectstorage.identity.DuplicateEmailException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.List;
import java.util.Objects;

/**
 * Centralized RFC 9457 Problem Details exception handler for MVC controllers.
 *
 * Ensures consistent {@code application/problem+json} error payloads without leaking stack traces,
 * SQL errors, constraint names, raw request bodies, rejected passwords, or internal file paths.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private final ProblemDetailFactory problemDetailFactory;

    public GlobalExceptionHandler(ProblemDetailFactory problemDetailFactory) {
        this.problemDetailFactory = Objects.requireNonNull(
                problemDetailFactory, "problemDetailFactory must not be null");
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException ex,
                                                          HttpServletRequest request) {
        // Expose field name and safe validation message only — never rejectedValue (may hold passwords).
        List<ProblemDetailFactory.FieldErrorDetail> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(err -> new ProblemDetailFactory.FieldErrorDetail(
                        err.getField(),
                        err.getDefaultMessage() != null ? err.getDefaultMessage() : "Invalid value."))
                .toList();
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "validation-failed",
                "Validation Failed",
                "One or more request fields are invalid.",
                "VALIDATION_FAILED",
                request,
                errors));
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<ProblemDetail> handleMethodValidation(HandlerMethodValidationException ex,
                                                                HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "validation-failed",
                "Validation Failed",
                "One or more request parameters are invalid.",
                "VALIDATION_FAILED",
                request));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ProblemDetail> handleConstraintViolation(ConstraintViolationException ex,
                                                                   HttpServletRequest request) {
        List<ProblemDetailFactory.FieldErrorDetail> errors = ex.getConstraintViolations().stream()
                .map(v -> new ProblemDetailFactory.FieldErrorDetail(
                        v.getPropertyPath().toString(),
                        v.getMessage() != null ? v.getMessage() : "Invalid value."))
                .toList();
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "validation-failed",
                "Validation Failed",
                "One or more request values are invalid.",
                "VALIDATION_FAILED",
                request,
                errors));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleMalformedJson(HttpMessageNotReadableException ex,
                                                             HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "malformed-request",
                "Malformed Request Body",
                "The request body could not be parsed.",
                "MALFORMED_REQUEST",
                request));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<ProblemDetail> handleBadParameter(Exception ex, HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "invalid-parameter",
                "Invalid Request Parameter",
                "A required request parameter is missing or invalid.",
                "INVALID_PARAMETER",
                request));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ProblemDetail> handleMissingHeader(MissingRequestHeaderException ex,
                                                             HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "missing-header",
                "Missing Required Header",
                "A required request header is missing.",
                "MISSING_HEADER",
                request));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex,
                                                                HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.METHOD_NOT_ALLOWED,
                "method-not-allowed",
                "Method Not Allowed",
                "The HTTP method is not supported for this endpoint.",
                "METHOD_NOT_ALLOWED",
                request));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException ex,
                                                                    HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported-media-type",
                "Unsupported Media Type",
                "The request Content-Type is not supported for this endpoint.",
                "UNSUPPORTED_MEDIA_TYPE",
                request));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(NoResourceFoundException ex,
                                                        HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.NOT_FOUND,
                "not-found",
                "Resource Not Found",
                "The requested resource was not found.",
                "RESOURCE_NOT_FOUND",
                request));
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> handleApiException(ApiException ex,
                                                            HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                ex.getStatus(),
                ex.getSlug(),
                ex.getTitle(),
                ex.getMessage(),
                ex.getErrorCode(),
                request));
    }

    @ExceptionHandler(DuplicateEmailException.class)
    public ResponseEntity<ProblemDetail> handleDuplicateEmail(DuplicateEmailException ex,
                                                              HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.CONFLICT,
                "duplicate-email",
                "Email Already Registered",
                "An account with this email address already exists.",
                "DUPLICATE_EMAIL",
                request));
    }

    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ProblemDetail> handleRateLimit(RateLimitExceededException ex,
                                                         HttpServletRequest request) {
        ProblemDetail problem = problemDetailFactory.create(
                HttpStatus.TOO_MANY_REQUESTS,
                "rate-limit-exceeded",
                "Rate Limit Exceeded",
                "Too many requests. Please wait before trying again.",
                "RATE_LIMIT_EXCEEDED",
                request);
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(RateLimitServiceUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleRateLimitUnavailable(RateLimitServiceUnavailableException ex,
                                                                    HttpServletRequest request) {
        ProblemDetail problem = problemDetailFactory.create(
                HttpStatus.SERVICE_UNAVAILABLE,
                "rate-limiter-unavailable",
                "Service Temporarily Unavailable",
                "Request throttling is temporarily unavailable. Please retry shortly.",
                "RATE_LIMITER_UNAVAILABLE",
                request);
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(IllegalArgumentException ex,
                                                               HttpServletRequest request) {
        log.warn("Rejected invalid request argument (type={})", ex.getClass().getSimpleName());
        return respond(problemDetailFactory.create(
                HttpStatus.BAD_REQUEST,
                "invalid-request",
                "Invalid Request",
                "The request contained an invalid value.",
                "INVALID_REQUEST",
                request));
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ProblemDetail> handleAuthentication(AuthenticationException ex,
                                                              HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.UNAUTHORIZED,
                "unauthorized",
                "Unauthorized",
                "Authentication is required or credentials are invalid.",
                "UNAUTHORIZED",
                request));
    }

    @ExceptionHandler(CsrfException.class)
    public ResponseEntity<ProblemDetail> handleCsrf(CsrfException ex, HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.FORBIDDEN,
                "csrf-invalid",
                "Invalid CSRF Token",
                "The CSRF token is missing or invalid. Refresh the token and resubmit.",
                "CSRF_INVALID",
                request));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex,
                                                            HttpServletRequest request) {
        return respond(problemDetailFactory.create(
                HttpStatus.FORBIDDEN,
                "forbidden",
                "Forbidden",
                "You do not have permission to perform this action.",
                "FORBIDDEN",
                request));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ProblemDetail> handleDataIntegrity(DataIntegrityViolationException ex,
                                                             HttpServletRequest request) {
        // Never convert arbitrary DB integrity violations into duplicate-email responses.
        log.error("Unhandled data integrity violation (exception={})", ex.getClass().getSimpleName());
        return respond(problemDetailFactory.create(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-error",
                "Internal Server Error",
                "An unexpected error occurred while processing the request.",
                "INTERNAL_ERROR",
                request));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpected(Exception ex, HttpServletRequest request) {
        log.error("Unhandled server exception (exception={})", ex.getClass().getSimpleName(), ex);
        return respond(problemDetailFactory.create(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal-error",
                "Internal Server Error",
                "An unexpected error occurred while processing the request.",
                "INTERNAL_ERROR",
                request));
    }

    private static ResponseEntity<ProblemDetail> respond(ProblemDetail problem) {
        return ResponseEntity
                .status(problem.getStatus())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}
