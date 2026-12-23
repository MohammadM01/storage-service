package com.objectstorage;

import com.objectstorage.identity.DuplicateEmailException;
import com.objectstorage.identity.EncodedPassword;
import com.objectstorage.identity.PasswordHasher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * Real PostgreSQL 17 integration tests verifying RegistrationService encodes passwords with
 * Argon2id OUTSIDE any database transaction, stores only the encoded hash, creates the default
 * 2 GiB quota atomically, and preserves duplicate-email rejection.
 */
@SpringBootTest
@Import(PostgresTestcontainerConfiguration.class)
class RegistrationSecurityIntegrationTest {

    private static final long TWO_GIB = 2_147_483_648L;
    private static final String EXPECTED_PREFIX = "{argon2}$argon2id$v=19$m=19456,t=2,p=1$";

    @Autowired
    private RegistrationService registrationService;

    @MockitoSpyBean
    private PasswordHasher passwordHasher;

    @Autowired
    private DataSource dataSource;

    @Test
    void shouldHashOutsideTransactionPersistArgon2idAndInitializeDefaultQuota() throws Exception {
        String rawPassword = "Synthetic-Integration-Password-9!";
        String email = uniqueEmail("sec-reg");
        RegistrationRequest request = new RegistrationRequest(email, rawPassword);
        assertFalse(request.toString().contains(rawPassword));
        assertFalse(request.toString().contains(email));

        AtomicBoolean txActiveDuringHashing = new AtomicBoolean(true);
        AtomicBoolean encodeInvoked = new AtomicBoolean(false);
        doAnswer(invocation -> {
            encodeInvoked.set(true);
            txActiveDuringHashing.set(TransactionSynchronizationManager.isActualTransactionActive());
            return invocation.callRealMethod();
        }).when(passwordHasher).encode(anyString());

        RegistrationResult result = registrationService.register(request);

        assertTrue(encodeInvoked.get(), "Expected PasswordHasher.encode to be invoked");
        assertFalse(txActiveDuringHashing.get(),
                "Argon2id hashing MUST execute outside any active database transaction");

        // Independent JDBC verification — never log raw or encoded passwords.
        String storedHash;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT u.email, u.password_hash, u.account_status, " +
                             "q.max_quota_bytes, q.active_bytes, q.historical_bytes, " +
                             "q.recycle_bin_bytes, q.pending_cleanup_bytes, q.reserved_bytes " +
                             "FROM users u JOIN storage_quotas q ON q.user_id = u.user_id " +
                             "WHERE u.user_id = ?")) {
            ps.setObject(1, result.userId());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(email, rs.getString("email"));
                assertEquals("ACTIVE", rs.getString("account_status"));
                storedHash = rs.getString("password_hash");
                assertEquals(TWO_GIB, rs.getLong("max_quota_bytes"));
                assertEquals(0L, rs.getLong("active_bytes"));
                assertEquals(0L, rs.getLong("historical_bytes"));
                assertEquals(0L, rs.getLong("recycle_bin_bytes"));
                assertEquals(0L, rs.getLong("pending_cleanup_bytes"));
                assertEquals(0L, rs.getLong("reserved_bytes"));
                assertFalse(rs.next());
            }
        }

        assertNotEquals(rawPassword, storedHash);
        assertTrue(storedHash.startsWith(EXPECTED_PREFIX));
        EncodedPassword encoded = new EncodedPassword(storedHash);
        assertTrue(passwordHasher.matches(rawPassword, encoded));
        assertFalse(passwordHasher.matches("Wrong-Password-9!", encoded));

        // Duplicate registration still rejected cleanly with exact count preserved.
        assertThrows(DuplicateEmailException.class, () ->
                registrationService.register(new RegistrationRequest(email.toUpperCase(Locale.ROOT), rawPassword)));
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM users WHERE email = ?")) {
            ps.setString(1, email);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    private static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
    }
}
