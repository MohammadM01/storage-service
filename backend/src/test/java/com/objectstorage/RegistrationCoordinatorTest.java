package com.objectstorage;

import com.objectstorage.identity.ApprovalStatus;
import com.objectstorage.identity.AuthService;
import com.objectstorage.identity.DuplicateEmailException;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.RegisteredUser;
import com.objectstorage.quota.QuotaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Focused unit tests for {@link RegistrationCoordinator} and boundary value types.
 *
 * Note: Mocked unit tests verify call ordering, parameter forwarding, and error propagation only;
 * they do NOT prove PostgreSQL transaction atomicity or rollback (see RegistrationIntegrationTest).
 */
@ExtendWith(MockitoExtension.class)
class RegistrationCoordinatorTest {

    private static final String DUMMY_HASH =
            "{argon2}$argon2id$v=19$m=19456,t=2,p=1$c3ludGhldGljc2FsdDE2Yg$c3ludGhldGljaGFzaDMyYnl0ZXNmb3J1bml0dGVzdHM";
    private static final long TWO_GIB = 2_147_483_648L;
    private static final Instant FIXED_TIME = Instant.parse("2026-12-20T04:00:00Z");

    @Mock
    private AuthService authService;

    @Mock
    private QuotaService quotaService;

    private RegistrationCoordinator registrationCoordinator;

    @BeforeEach
    void setUp() {
        registrationCoordinator = new RegistrationCoordinator(authService, quotaService, false);
    }

    @Test
    void shouldCoordinateUserCreationAndSingleQuotaInitialization() {
        UUID userId = UUID.randomUUID();
        EncodedPassword encoded = new EncodedPassword(DUMMY_HASH);
        RegistrationCommand command = new RegistrationCommand("Alice@Example.com", encoded);
        RegisteredUser created = new RegisteredUser(userId, "alice@example.com", "ACTIVE", FIXED_TIME);

        when(authService.createUser("Alice@Example.com", encoded, ApprovalStatus.APPROVED)).thenReturn(created);
        when(quotaService.initializeDefaultQuota(userId)).thenReturn(TWO_GIB);

        RegistrationResult result = registrationCoordinator.register(command);

        assertEquals(userId, result.userId());
        assertEquals("alice@example.com", result.email());
        assertEquals("ACTIVE", result.accountStatus());
        assertEquals("APPROVED", result.approvalStatus());
        assertEquals(TWO_GIB, result.maxQuotaBytes());
        assertEquals(FIXED_TIME, result.createdAt());

        verify(authService).createUser("Alice@Example.com", encoded, ApprovalStatus.APPROVED);
        verify(quotaService).initializeDefaultQuota(userId);
    }

    @Test
    void shouldCreatePendingUserWhenApprovalModeIsRequired() {
        RegistrationCoordinator approvalCoordinator =
                new RegistrationCoordinator(authService, quotaService, true);
        UUID userId = UUID.randomUUID();
        EncodedPassword encoded = new EncodedPassword(DUMMY_HASH);
        RegistrationCommand command = new RegistrationCommand("pending@example.com", encoded);
        RegisteredUser created = new RegisteredUser(
                userId, "pending@example.com", "ACTIVE", ApprovalStatus.PENDING_APPROVAL.name(), "USER", FIXED_TIME);

        when(authService.createUser("pending@example.com", encoded, ApprovalStatus.PENDING_APPROVAL))
                .thenReturn(created);
        when(quotaService.initializeDefaultQuota(userId)).thenReturn(TWO_GIB);

        RegistrationResult result = approvalCoordinator.register(command);
        assertEquals("PENDING_APPROVAL", result.approvalStatus());
        verify(authService).createUser("pending@example.com", encoded, ApprovalStatus.PENDING_APPROVAL);
    }

    @Test
    void shouldNotInitializeQuotaWhenIdentityCreationFails() {
        EncodedPassword encoded = new EncodedPassword(DUMMY_HASH);
        RegistrationCommand command = new RegistrationCommand("dup@example.com", encoded);

        when(authService.createUser("dup@example.com", encoded, ApprovalStatus.APPROVED))
                .thenThrow(new DuplicateEmailException(new RuntimeException("unique violation")));

        assertThrows(DuplicateEmailException.class, () -> registrationCoordinator.register(command));
        verifyNoInteractions(quotaService);
    }

    @Test
    void shouldPropagateQuotaInitializationFailure() {
        UUID userId = UUID.randomUUID();
        EncodedPassword encoded = new EncodedPassword(DUMMY_HASH);
        RegistrationCommand command = new RegistrationCommand("fail@example.com", encoded);
        RegisteredUser created = new RegisteredUser(userId, "fail@example.com", "ACTIVE", FIXED_TIME);

        when(authService.createUser("fail@example.com", encoded, ApprovalStatus.APPROVED)).thenReturn(created);
        when(quotaService.initializeDefaultQuota(userId))
                .thenThrow(new IllegalStateException("quota init failed"));

        assertThrows(IllegalStateException.class, () -> registrationCoordinator.register(command));
        verify(quotaService).initializeDefaultQuota(userId);
    }

    @Test
    void shouldValidateValueTypesAndRedactSensitiveDataInToString() {
        EncodedPassword encoded = new EncodedPassword(DUMMY_HASH);
        RegistrationCommand command = new RegistrationCommand("secret@example.com", encoded);
        RegistrationResult result = new RegistrationResult(
                UUID.randomUUID(), "secret@example.com", "ACTIVE", TWO_GIB, FIXED_TIME);

        assertFalse(encoded.toString().contains(DUMMY_HASH));
        assertFalse(command.toString().contains(DUMMY_HASH));
        assertFalse(command.toString().contains("secret@example.com"));
        assertFalse(result.toString().contains(DUMMY_HASH));

        assertThrows(NullPointerException.class, () -> new EncodedPassword(null));
        assertThrows(IllegalArgumentException.class, () -> new EncodedPassword("   "));
        assertThrows(IllegalArgumentException.class, () -> new EncodedPassword("h".repeat(513)));
        assertThrows(NullPointerException.class, () -> new RegistrationCommand(null, encoded));
        assertThrows(NullPointerException.class, () -> new RegistrationCommand("a@b.com", null));
        assertThrows(NullPointerException.class, () -> registrationCoordinator.register(null));
    }
}
