package com.objectstorage.common.web;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @Test
    void shouldAcceptSafeClientCorrelationIdAndClearMdcAfterRequest() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/test");
        req.addHeader(CorrelationIdFilter.HEADER_NAME, "req-abc_123.456");
        MockHttpServletResponse res = new MockHttpServletResponse();

        filter.doFilter(req, res, (r, s) -> assertEquals("req-abc_123.456", MDC.get(CorrelationIdFilter.MDC_KEY)));

        assertEquals("req-abc_123.456", res.getHeader(CorrelationIdFilter.HEADER_NAME));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }

    @Test
    void shouldRejectUnsafeOrOverlongClientCorrelationIdsAndGenerateUuid() throws Exception {
        String[] unsafeIds = {
                "",
                "   ",
                "abc\r\nInjected: header",
                "abc def",
                "a".repeat(65),
                "bad/id?token=secret"
        };
        for (String unsafe : unsafeIds) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/test");
            req.addHeader(CorrelationIdFilter.HEADER_NAME, unsafe);
            MockHttpServletResponse res = new MockHttpServletResponse();

            filter.doFilter(req, res, (r, s) -> {
                String id = MDC.get(CorrelationIdFilter.MDC_KEY);
                assertTrue(id != null && !id.equals(unsafe));
                UUID.fromString(id);
            });

            assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
        }
    }

    @Test
    void shouldClearMdcOnExceptionAndIsolateSequentialRequests() throws Exception {
        MockHttpServletRequest req1 = new MockHttpServletRequest("GET", "/api/v1/one");
        MockHttpServletResponse res1 = new MockHttpServletResponse();

        assertThrows(ServletException.class, () ->
                filter.doFilter(req1, res1, (r, s) -> {
                    throw new ServletException("boom");
                }));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));

        MockHttpServletRequest req2 = new MockHttpServletRequest("GET", "/api/v1/two");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(req2, res2, (r, s) -> {
        });

        assertNotEquals(res1.getHeader(CorrelationIdFilter.HEADER_NAME),
                res2.getHeader(CorrelationIdFilter.HEADER_NAME));
        assertNull(MDC.get(CorrelationIdFilter.MDC_KEY));
    }
}
