package com.objectstorage.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Assigns a validated or freshly generated correlation ID to every incoming request,
 * exposes it via response header {@code X-Correlation-Id} and request attribute, and
 * binds it to SLF4J {@link MDC} for the request lifetime (always cleared in {@code finally}).
 *
 * Runs at {@link Ordered#HIGHEST_PRECEDENCE} so Spring Security 401/403 responses carry the
 * exact same correlation ID as MVC controller responses.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";
    public static final String REQUEST_ATTRIBUTE = CorrelationIdFilter.class.getName() + ".CORRELATION_ID";

    private static final int MAX_LENGTH = 64;
    // Allow only safe ASCII characters to prevent CR/LF log injection and header smuggling.
    private static final Pattern SAFE_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String correlationId = resolveCorrelationId(request.getHeader(HEADER_NAME));
        request.setAttribute(REQUEST_ATTRIBUTE, correlationId);
        response.setHeader(HEADER_NAME, correlationId);
        MDC.put(MDC_KEY, correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    public static String currentCorrelationId(HttpServletRequest request) {
        if (request != null) {
            Object attr = request.getAttribute(REQUEST_ATTRIBUTE);
            if (attr instanceof String id && !id.isEmpty()) {
                return id;
            }
        }
        String mdc = MDC.get(MDC_KEY);
        return (mdc != null && !mdc.isEmpty()) ? mdc : UUID.randomUUID().toString();
    }

    static String resolveCorrelationId(String clientHeader) {
        if (clientHeader != null
                && !clientHeader.isEmpty()
                && clientHeader.length() <= MAX_LENGTH
                && SAFE_ID_PATTERN.matcher(clientHeader).matches()) {
            return clientHeader;
        }
        return UUID.randomUUID().toString();
    }
}
