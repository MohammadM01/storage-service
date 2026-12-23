package com.objectstorage;

import com.objectstorage.identity.DuplicateEmailException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * Opt-in provisioning hook exclusively for isolated demonstration environments
 * ({@code DEMO_MODE_ENABLED=true}).
 *
 * Creates up to two disposable standard {@code USER} accounts supplied via environment
 * variables (never hardcoded, never granted ADMIN role, and never logged).
 */
@Component
@ConditionalOnProperty(name = "app.demo.enabled", havingValue = "true")
class DemoAccountProvisioningRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoAccountProvisioningRunner.class);

    private final RegistrationService registrationService;
    private final String user1Email;
    private final String user1Password;
    private final String user2Email;
    private final String user2Password;

    DemoAccountProvisioningRunner(
            RegistrationService registrationService,
            @Value("${app.demo.user1-email:}") String user1Email,
            @Value("${app.demo.user1-password:}") String user1Password,
            @Value("${app.demo.user2-email:}") String user2Email,
            @Value("${app.demo.user2-password:}") String user2Password) {
        this.registrationService = Objects.requireNonNull(registrationService);
        this.user1Email = user1Email != null ? user1Email.trim() : "";
        this.user1Password = user1Password != null ? user1Password : "";
        this.user2Email = user2Email != null ? user2Email.trim() : "";
        this.user2Password = user2Password != null ? user2Password : "";
    }

    @Override
    public void run(ApplicationArguments args) {
        provisionSlot("demo-user-1", user1Email, user1Password);
        provisionSlot("demo-user-2", user2Email, user2Password);
    }

    private void provisionSlot(String slotLabel, String email, String password) {
        if (email.isEmpty() && password.isEmpty()) {
            return;
        }
        if (email.isEmpty() || password.length() < 12 || password.length() > 128) {
            throw new IllegalStateException(
                    "Invalid demo account configuration for " + slotLabel + ": email and 12-128 char password required");
        }
        try {
            RegistrationResult result = registrationService.register(new RegistrationRequest(email, password));
            log.info("Provisioned standard USER account for {} (userId={}).", slotLabel, result.userId());
        } catch (DuplicateEmailException ex) {
            log.info("Demo account {} already exists; skipping provisioning.", slotLabel);
        }
    }
}
