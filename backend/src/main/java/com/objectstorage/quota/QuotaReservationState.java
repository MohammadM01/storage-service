package com.objectstorage.quota;

/**
 * Reservation lifecycle states matching {@code chk_quota_reservations_state}
 * in V4__init_uploads_and_reservations.sql.
 */
enum QuotaReservationState {
    HELD,
    CONVERTED,
    RELEASED
}
