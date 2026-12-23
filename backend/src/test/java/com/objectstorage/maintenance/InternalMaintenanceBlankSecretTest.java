package com.objectstorage.maintenance;

import com.objectstorage.common.exception.ProblemDetailFactory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Ensures the daily Vercel Cron maintenance endpoint fails closed when CRON_SECRET is unset or blank.
 */
class InternalMaintenanceBlankSecretTest {

    @Test
    void rejectsRequestsWhenConfiguredSecretIsBlank() throws Exception {
        CloudMaintenanceService service = mock(CloudMaintenanceService.class);
        ProblemDetailFactory problems = mock(ProblemDetailFactory.class);
        InternalMaintenanceController controller = new InternalMaintenanceController(service, problems, "   ");

        HttpServletRequest req = mock(HttpServletRequest.class);
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(req.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn("Bearer anything");

        controller.runDailyMaintenance(req, resp);

        verifyNoInteractions(service);
        verify(problems).writeResponse(
                req,
                resp,
                HttpStatus.UNAUTHORIZED,
                "unauthorized",
                "Unauthorized",
                "Valid maintenance authorization is required.",
                "CRON_UNAUTHORIZED");
    }

    @Test
    void rejectsMissingOrMalformedBearerHeader() throws Exception {
        CloudMaintenanceService service = mock(CloudMaintenanceService.class);
        ProblemDetailFactory problems = mock(ProblemDetailFactory.class);
        InternalMaintenanceController controller = new InternalMaintenanceController(service, problems, "super-secret-value");

        HttpServletRequest req1 = mock(HttpServletRequest.class);
        HttpServletResponse resp1 = mock(HttpServletResponse.class);
        when(req1.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn(null);
        controller.runDailyMaintenance(req1, resp1);

        HttpServletRequest req2 = mock(HttpServletRequest.class);
        HttpServletResponse resp2 = mock(HttpServletResponse.class);
        when(req2.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn("Basic super-secret-value");
        controller.runDailyMaintenance(req2, resp2);

        HttpServletRequest req3 = mock(HttpServletRequest.class);
        HttpServletResponse resp3 = mock(HttpServletResponse.class);
        when(req3.getHeader(HttpHeaders.AUTHORIZATION)).thenReturn("Bearer wrong-secret");
        controller.runDailyMaintenance(req3, resp3);

        verifyNoInteractions(service);
        verify(problems).writeResponse(
                req1, resp1, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                "Valid maintenance authorization is required.", "CRON_UNAUTHORIZED");
        verify(problems).writeResponse(
                req2, resp2, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                "Valid maintenance authorization is required.", "CRON_UNAUTHORIZED");
        verify(problems).writeResponse(
                req3, resp3, HttpStatus.UNAUTHORIZED, "unauthorized", "Unauthorized",
                "Valid maintenance authorization is required.", "CRON_UNAUTHORIZED");
    }
}
