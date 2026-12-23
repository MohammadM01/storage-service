package com.objectstorage.identity;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.io.Serial;
import java.io.Serializable;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Minimal, serializable authenticated principal persisted inside Spring Session JDBC.
 *
 * Holds NO password hash, NO JPA entity, NO recovery tokens, and NO session identifier.
 * Live account status and role are re-verified against PostgreSQL on every protected request.
 */
public final class AuthenticatedUser implements UserDetails, Serializable {

    @Serial
    private static final long serialVersionUID = 2L;

    private final UUID userId;
    private final String email;
    private final UserRole role;

    public AuthenticatedUser(UUID userId, String email) {
        this(userId, email, UserRole.USER);
    }

    public AuthenticatedUser(UUID userId, String email, UserRole role) {
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.email = Objects.requireNonNull(email, "email must not be null");
        this.role = Objects.requireNonNull(role, "role must not be null");
    }

    public UUID userId() {
        return userId;
    }

    public String email() {
        return email;
    }

    public UserRole role() {
        return role;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return List.of(new SimpleGrantedAuthority(role.authority()));
    }

    @Override
    public String getPassword() {
        // Password hash is never retained in session-persisted principals.
        return null;
    }

    @Override
    public String getUsername() {
        return email;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public String toString() {
        return "AuthenticatedUser{userId=" + userId + "}";
    }
}
