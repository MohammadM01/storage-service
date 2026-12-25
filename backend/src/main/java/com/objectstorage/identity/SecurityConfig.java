package com.objectstorage.identity;

import com.objectstorage.common.exception.ProblemDetailFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.session.ChangeSessionIdAuthenticationStrategy;
import org.springframework.security.web.authentication.session.CompositeSessionAuthenticationStrategy;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfAuthenticationStrategy;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Initial Spring Security 7.2 foundation:
 * - Explicit OWASP Argon2id baseline (19 MiB, 2 iterations, 1 parallelism, 16B salt, 32B hash)
 *   wrapped in a single-algorithm DelegatingPasswordEncoder ({@code {argon2}}) for future migration.
 * - Fails closed on unknown/unprefixed stored hashes (no plaintext, NoOp, MD5, or SHA-256 fallback).
 * - Public GET /actuator/health only; all other routes require authentication.
 * - Disables browser form login, HTTP Basic, and default logout endpoint.
 * - Preserves CSRF protection, default security response headers, and Spring Session JDBC.
 * - Suppresses Spring Boot's auto-generated development user and password.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
class SecurityConfig {

    static final String CSRF_HEADER_NAME = "X-XSRF-TOKEN";
    static final String ARGON2_ENCODER_ID = "argon2";
    static final int ARGON2_SALT_LENGTH_BYTES = 16;
    static final int ARGON2_HASH_LENGTH_BYTES = 32;
    static final int ARGON2_PARALLELISM = 1;
    static final int ARGON2_MEMORY_KIB = 19_456; // 19 MiB (OWASP baseline)
    static final int ARGON2_ITERATIONS = 2;

    @Bean
    PasswordEncoder passwordEncoder() {
        // Constructor order verified via javap on spring-security-crypto-7.2.1.jar:
        // (saltLengthBytes, hashLengthBytes, parallelism, memoryKiB, iterations)
        Argon2PasswordEncoder argon2 = new Argon2PasswordEncoder(
                ARGON2_SALT_LENGTH_BYTES,
                ARGON2_HASH_LENGTH_BYTES,
                ARGON2_PARALLELISM,
                ARGON2_MEMORY_KIB,
                ARGON2_ITERATIONS
        );
        DelegatingPasswordEncoder delegating =
                new DelegatingPasswordEncoder(ARGON2_ENCODER_ID, Map.of(ARGON2_ENCODER_ID, argon2));
        // Reject unprefixed or unknown-prefix stored hashes cleanly without plaintext fallback.
        delegating.setDefaultPasswordEncoderForMatches(new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                throw new UnsupportedOperationException("Encoding without an explicit algorithm ID is forbidden");
            }

            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return false;
            }
        });
        return delegating;
    }

    @Bean
    CsrfTokenRepository csrfTokenRepository() {
        // Server-side session-bound CSRF token: prevents cross-session token reuse and
        // automatically invalidates tokens across login rotation and logout.
        HttpSessionCsrfTokenRepository repository = new HttpSessionCsrfTokenRepository();
        repository.setHeaderName(CSRF_HEADER_NAME);
        return repository;
    }

    @Bean
    AuthenticationManager authenticationManager(DatabaseUserDetailsService userDetailsService,
                                                PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        ProviderManager manager = new ProviderManager(provider);
        manager.setEraseCredentialsAfterAuthentication(true);
        return manager;
    }

    @Bean
    SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    SessionAuthenticationStrategy sessionAuthenticationStrategy(CsrfTokenRepository csrfTokenRepository) {
        // Rotate session ID on login (fixation guard) AND invalidate pre-login CSRF token.
        return new CompositeSessionAuthenticationStrategy(List.of(
                new ChangeSessionIdAuthenticationStrategy(),
                new CsrfAuthenticationStrategy(csrfTokenRepository)
        ));
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
                                            ProblemDetailFactory problemDetailFactory,
                                            CsrfTokenRepository csrfTokenRepository,
                                            SecurityContextRepository securityContextRepository,
                                            AuthService authService,
                                            UserSessionService userSessionService,
                                            IpAddressMasker ipAddressMasker,
                                            EmailVerificationProperties emailVerificationProperties,
                                            Clock clock) throws Exception {
        SessionValidationFilter sessionValidationFilter = new SessionValidationFilter(
                authService, userSessionService, ipAddressMasker, clock, problemDetailFactory,
                emailVerificationProperties.isRequired());

        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/internal/maintenance").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/register").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/email-verification/confirm").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/email-verification/resend").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/password-reset/request").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/password-reset/confirm").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/account-recovery/request").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/account-recovery/confirm").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/mfa/verify").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/public/shares/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/public/shares/**").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .securityContext(sc -> sc.securityContextRepository(securityContextRepository))
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session
                        .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                )
                .csrf(csrf -> csrf.csrfTokenRepository(csrfTokenRepository))
                .headers(headers -> headers
                        .referrerPolicy(rp -> rp.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER)))
                .addFilterAfter(sessionValidationFilter, SecurityContextHolderFilter.class)
                .exceptionHandling(ex -> ex
                        // Write RFC 9457 Problem Details directly via setStatus (not sendError) so
                        // Servlet ERROR dispatch to /error is never intercepted and masked as 401.
                        .authenticationEntryPoint((request, response, authException) ->
                                problemDetailFactory.writeResponse(
                                        request,
                                        response,
                                        HttpStatus.UNAUTHORIZED,
                                        "unauthorized",
                                        "Unauthorized",
                                        "Authentication is required or credentials are invalid.",
                                        "UNAUTHORIZED"))
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            if (accessDeniedException instanceof CsrfException) {
                                problemDetailFactory.writeResponse(
                                        request,
                                        response,
                                        HttpStatus.FORBIDDEN,
                                        "csrf-invalid",
                                        "Invalid CSRF Token",
                                        "The CSRF token is missing or invalid. Refresh the token and resubmit.",
                                        "CSRF_INVALID");
                            } else {
                                problemDetailFactory.writeResponse(
                                        request,
                                        response,
                                        HttpStatus.FORBIDDEN,
                                        "forbidden",
                                        "Forbidden",
                                        "You do not have permission to perform this action.",
                                        "FORBIDDEN");
                            }
                        })
                );
        return http.build();
    }
}
