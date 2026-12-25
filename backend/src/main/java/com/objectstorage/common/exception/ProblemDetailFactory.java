package com.objectstorage.common.exception;

import com.objectstorage.common.web.CorrelationIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * Shared RFC 9457 Problem Details builder and servlet writer used consistently by both
 * {@link GlobalExceptionHandler} and Spring Security filter handlers.
 */
@Component
public class ProblemDetailFactory {

    private static final String PROBLEM_TYPE_BASE = "https://api.objectstorage.local/problems/";

    private final ObjectMapper objectMapper;

    public ProblemDetailFactory(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public ProblemDetail create(HttpStatus status,
                                String slug,
                                String title,
                                String detail,
                                String errorCode,
                                HttpServletRequest request) {
        return create(status, slug, title, detail, errorCode, request, null);
    }

    public ProblemDetail create(HttpStatus status,
                                String slug,
                                String title,
                                String detail,
                                String errorCode,
                                HttpServletRequest request,
                                List<FieldErrorDetail> errors) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(PROBLEM_TYPE_BASE + slug));
        problem.setTitle(title);
        if (request != null) {
            // Request URI path only — never include raw query strings that could carry tokens.
            problem.setInstance(URI.create(safePath(request.getRequestURI())));
        }
        problem.setProperty("errorCode", errorCode);
        problem.setProperty("correlationId", CorrelationIdFilter.currentCorrelationId(request));
        if (errors != null && !errors.isEmpty()) {
            problem.setProperty("errors", errors);
        }
        return problem;
    }

    /**
     * Writes an RFC 9457 response directly to the servlet response using {@code setStatus}
     * (never {@code sendError}) so Spring Security does not trigger an {@code /error} re-dispatch.
     */
    public void writeResponse(HttpServletRequest request,
                              HttpServletResponse response,
                              HttpStatus status,
                              String slug,
                              String title,
                              String detail,
                              String errorCode) throws IOException {
        ProblemDetail problem = create(status, slug, title, detail, errorCode, request);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getOutputStream(), problem);
    }

    private static final String PUBLIC_SHARE_PREFIX = "/api/v1/public/shares/";
    private static final String PUBLIC_SHARE_PAGE_PREFIX = "/s/";

    private static String safePath(String requestUri) {
        if (requestUri == null || requestUri.isBlank()) {
            return "/";
        }
        int queryIdx = requestUri.indexOf('?');
        String path = queryIdx >= 0 ? requestUri.substring(0, queryIdx) : requestUri;
        if (path.startsWith(PUBLIC_SHARE_PREFIX) && path.length() > PUBLIC_SHARE_PREFIX.length()) {
            // Use RFC 3986-safe marker (brackets fail URI.create and trigger /error -> 401).
            return PUBLIC_SHARE_PREFIX + "REDACTED";
        }
        if (path.startsWith(PUBLIC_SHARE_PAGE_PREFIX) && path.length() > PUBLIC_SHARE_PAGE_PREFIX.length()) {
            return PUBLIC_SHARE_PAGE_PREFIX + "REDACTED";
        }
        return path;
    }

    public record FieldErrorDetail(String field, String message) {
    }
}
