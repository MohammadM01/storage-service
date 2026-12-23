package com.objectstorage.identity;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Identity-backed {@link UserDetailsService} used solely during authentication.
 *
 * Returns a package-private transient {@link DatabaseUserDetails} carrying the encoded Argon2id
 * hash strictly for {@code DaoAuthenticationProvider} verification; it is never stored in session.
 */
@Service
class DatabaseUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;

    DatabaseUserDetailsService(UserRepository userRepository) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String rawEmail) throws UsernameNotFoundException {
        String normalized;
        try {
            normalized = UserEntity.normalizeEmail(rawEmail);
        } catch (IllegalArgumentException ex) {
            throw new UsernameNotFoundException("Invalid credentials");
        }
        UserEntity user = userRepository.findByEmail(normalized)
                .orElseThrow(() -> new UsernameNotFoundException("Invalid credentials"));
        return new DatabaseUserDetails(
                user.getUserId(),
                user.getEmail(),
                user.getPasswordHash(),
                user.getAccountStatus() == AccountStatus.ACTIVE,
                user.getApprovalStatus(),
                user.getRole(),
                user.isEmailVerified(),
                user.getEmailVerifiedAt(),
                user.getCreatedAt());
    }

    static final class DatabaseUserDetails implements UserDetails {
        private final UUID userId;
        private final String email;
        private final String passwordHash;
        private final boolean enabled;
        private final ApprovalStatus approvalStatus;
        private final UserRole role;
        private final boolean emailVerified;
        private final Instant emailVerifiedAt;
        private final Instant createdAt;

        DatabaseUserDetails(UUID userId,
                            String email,
                            String passwordHash,
                            boolean enabled,
                            ApprovalStatus approvalStatus,
                            UserRole role,
                            boolean emailVerified,
                            Instant emailVerifiedAt,
                            Instant createdAt) {
            this.userId = userId;
            this.email = email;
            this.passwordHash = passwordHash;
            this.enabled = enabled;
            this.approvalStatus = approvalStatus;
            this.role = role;
            this.emailVerified = emailVerified;
            this.emailVerifiedAt = emailVerifiedAt;
            this.createdAt = createdAt;
        }

        UUID userId() {
            return userId;
        }

        String email() {
            return email;
        }

        ApprovalStatus approvalStatus() {
            return approvalStatus;
        }

        UserRole role() {
            return role;
        }

        boolean emailVerified() {
            return emailVerified;
        }

        Instant emailVerifiedAt() {
            return emailVerifiedAt;
        }

        Instant createdAt() {
            return createdAt;
        }

        @Override
        public Collection<? extends GrantedAuthority> getAuthorities() {
            return List.of(new SimpleGrantedAuthority(role.authority()));
        }

        @Override
        public String getPassword() {
            return passwordHash;
        }

        @Override
        public String getUsername() {
            return email;
        }

        @Override
        public boolean isEnabled() {
            return enabled;
        }

        @Override
        public String toString() {
            return "DatabaseUserDetails{userId=" + userId + ", enabled=" + enabled + "}";
        }
    }
}
