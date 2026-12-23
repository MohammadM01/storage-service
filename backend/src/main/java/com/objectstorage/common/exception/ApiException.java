package com.objectstorage.common.exception;

import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * Minimal base exception carrying HTTP status, RFC 9457 slug, title, and machine-readable
 * errorCode so domain modules can signal exact API errors without leaking internal details.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String slug;
    private final String title;
    private final String errorCode;

    public ApiException(HttpStatus status, String slug, String title, String detail, String errorCode) {
        super(detail);
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.slug = Objects.requireNonNull(slug, "slug must not be null");
        this.title = Objects.requireNonNull(title, "title must not be null");
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getSlug() {
        return slug;
    }

    public String getTitle() {
        return title;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
