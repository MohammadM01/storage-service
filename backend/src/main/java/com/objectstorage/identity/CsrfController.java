package com.objectstorage.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the active session-bound CSRF token for same-origin SPA clients.
 * Always responds with {@code Cache-Control: no-store} so tokens are never cached.
 */
@RestController
@RequestMapping("/api/v1/auth")
class CsrfController {

    record CsrfTokenResponse(String headerName, String parameterName, String token) {
        @Override
        public String toString() {
            return "CsrfTokenResponse{headerName='" + headerName + "', token=[REDACTED]}";
        }
    }

    @GetMapping("/csrf")
    ResponseEntity<CsrfTokenResponse> csrf(HttpServletRequest request, HttpServletResponse response) {
        CsrfToken csrfToken = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        if (csrfToken == null) {
            csrfToken = (CsrfToken) request.getAttribute("_csrf");
        }
        if (csrfToken == null) {
            throw new IllegalStateException("CSRF token attribute is unavailable");
        }
        // Eagerly resolve token so Spring Security persists it in the server-side HTTP session.
        String tokenValue = csrfToken.getToken();
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(new CsrfTokenResponse(csrfToken.getHeaderName(), csrfToken.getParameterName(), tokenValue));
    }
}
