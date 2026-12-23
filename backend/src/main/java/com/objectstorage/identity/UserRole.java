package com.objectstorage.identity;

/**
 * Minimal application RBAC roles.
 * Public registrations always receive {@link #USER}; {@link #ADMIN} can only be granted
 * via the explicit operator-controlled bootstrap mechanism (never public APIs).
 */
public enum UserRole {
    USER,
    ADMIN;

    public String authority() {
        return "ROLE_" + name();
    }
}
