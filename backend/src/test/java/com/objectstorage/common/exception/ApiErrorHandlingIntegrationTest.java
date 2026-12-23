package com.objectstorage.common.exception;

import com.objectstorage.PostgresTestcontainerConfiguration;
import com.objectstorage.common.web.CorrelationIdFilter;
import com.objectstorage.identity.DuplicateEmailException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests verifying RFC 9457 Problem Details responses, validation redaction,
 * correlation ID propagation, and Spring Security 401/403 error integration using a test-only
 * controller fixture (zero dummy production endpoints).
 */
@SpringBootTest
@Import({PostgresTestcontainerConfiguration.class, ApiErrorHandlingIntegrationTest.TestFixtureConfig.class})
class ApiErrorHandlingIntegrationTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private CorrelationIdFilter correlationIdFilter;

    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(correlationIdFilter)
                .apply(springSecurity())
                .build();
    }

    @Test
    void shouldReturnProblemDetailWithFieldErrorsAndNeverExposeRejectedPassword() throws Exception {
        String rejectedSecret = "super-secret-rejected-pw";
        String body = "{\"email\":\"not-an-email\",\"password\":\"" + rejectedSecret + "\"}";

        var result = mockMvc.perform(post("/__test__/errors/validate")
                        .with(user("tester"))
                        .with(csrf())
                        .header(CorrelationIdFilter.HEADER_NAME, "corr-val-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn();

        String raw = result.getResponse().getContentAsString();
        JsonNode json = objectMapper.readTree(raw);
        assertEquals("VALIDATION_FAILED", json.get("errorCode").asText());
        assertEquals("corr-val-001", json.get("correlationId").asText());
        assertEquals("corr-val-001", result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME));
        assertTrue(json.get("errors").isArray() && json.get("errors").size() >= 1);
        assertFalse(raw.contains(rejectedSecret), "Rejected password value must never appear in error JSON");
    }

    @Test
    void shouldHandleMalformedJsonUnsupportedMediaMethodMissingHeaderAndBadParam() throws Exception {
        assertProblem(mockMvc.perform(post("/__test__/errors/validate")
                        .with(user("tester")).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"))
                .andExpect(status().isBadRequest()).andReturn(), "MALFORMED_REQUEST");

        assertProblem(mockMvc.perform(post("/__test__/errors/validate")
                        .with(user("tester")).with(csrf())
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType()).andReturn(), "UNSUPPORTED_MEDIA_TYPE");

        assertProblem(mockMvc.perform(get("/__test__/errors/validate")
                        .with(user("tester")))
                .andExpect(status().isMethodNotAllowed()).andReturn(), "METHOD_NOT_ALLOWED");

        assertProblem(mockMvc.perform(get("/__test__/errors/header")
                        .with(user("tester")))
                .andExpect(status().isBadRequest()).andReturn(), "MISSING_HEADER");

        assertProblem(mockMvc.perform(get("/__test__/errors/param")
                        .with(user("tester")).param("count", "not-a-number"))
                .andExpect(status().isBadRequest()).andReturn(), "INVALID_PARAMETER");
    }

    @Test
    void shouldDistinguishDuplicateEmailFromUnrelatedDbIntegrityAndHideInternals() throws Exception {
        assertProblem(mockMvc.perform(get("/__test__/errors/duplicate")
                        .with(user("tester")))
                .andExpect(status().isConflict()).andReturn(), "DUPLICATE_EMAIL");

        String dbBody = assertProblem(mockMvc.perform(get("/__test__/errors/db-integrity")
                        .with(user("tester")))
                .andExpect(status().isInternalServerError()).andReturn(), "INTERNAL_ERROR");
        assertFalse(dbBody.contains("fk_secret_constraint"));
        assertFalse(dbBody.contains("SELECT"));

        String boomBody = assertProblem(mockMvc.perform(get("/__test__/errors/unexpected")
                        .with(user("tester")))
                .andExpect(status().isInternalServerError()).andReturn(), "INTERNAL_ERROR");
        assertFalse(boomBody.contains("NullPointerException"));
        assertFalse(boomBody.contains("/internal/secret/path"));
        assertFalse(boomBody.contains("at com.objectstorage"));
    }

    @Test
    void shouldReturnConsistentProblemDetailFor401403AndCsrf() throws Exception {
        String r1 = assertProblem(mockMvc.perform(get("/__test__/errors/header"))
                .andExpect(status().isUnauthorized()).andReturn(), "UNAUTHORIZED");
        String r2 = assertProblem(mockMvc.perform(post("/__test__/errors/validate")
                        .with(user("tester"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"a@b.com\",\"password\":\"x\"}"))
                .andExpect(status().isForbidden()).andReturn(), "CSRF_INVALID");
        assertProblem(mockMvc.perform(get("/__test__/errors/forbidden")
                        .with(user("tester")))
                .andExpect(status().isForbidden()).andReturn(), "FORBIDDEN");

        JsonNode j1 = objectMapper.readTree(r1);
        JsonNode j2 = objectMapper.readTree(r2);
        assertNotEquals(j1.get("correlationId").asText(), j2.get("correlationId").asText());
    }

    private String assertProblem(org.springframework.test.web.servlet.MvcResult result,
                                 String expectedErrorCode) throws Exception {
        assertTrue(result.getResponse().getContentType() != null
                && result.getResponse().getContentType().startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE));
        String body = result.getResponse().getContentAsString();
        JsonNode json = objectMapper.readTree(body);
        assertEquals(expectedErrorCode, json.get("errorCode").asText());
        assertEquals(result.getResponse().getStatus(), json.get("status").asInt());
        assertEquals(result.getResponse().getHeader(CorrelationIdFilter.HEADER_NAME),
                json.get("correlationId").asText());
        assertTrue(json.hasNonNull("type"));
        assertTrue(json.hasNonNull("title"));
        assertTrue(json.hasNonNull("detail"));
        assertTrue(json.hasNonNull("instance"));
        return body;
    }

    @TestConfiguration
    static class TestFixtureConfig {
        @RestController
        static class TestErrorController {

            record SamplePayload(@Email @NotBlank String email, @NotBlank String password) {
            }

            @PostMapping("/__test__/errors/validate")
            void validate(@Valid @RequestBody SamplePayload payload) {
            }

            @GetMapping("/__test__/errors/header")
            void header(@RequestHeader("X-Required-Test") String value) {
            }

            @GetMapping("/__test__/errors/param")
            void param(@RequestParam int count) {
            }

            @GetMapping("/__test__/errors/duplicate")
            void duplicate() {
                throw new DuplicateEmailException(new RuntimeException("dup"));
            }

            @GetMapping("/__test__/errors/db-integrity")
            void dbIntegrity() {
                throw new DataIntegrityViolationException("SELECT * FROM secret; fk_secret_constraint");
            }

            @GetMapping("/__test__/errors/forbidden")
            void forbidden() {
                throw new AccessDeniedException("denied");
            }

            @GetMapping("/__test__/errors/unexpected")
            void unexpected() {
                throw new RuntimeException("NullPointerException at /internal/secret/path");
            }
        }
    }
}
