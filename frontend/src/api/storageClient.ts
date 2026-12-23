import axios from "axios";

/**
 * Isolated, credential-free HTTP client used exclusively for direct browser-to-object-storage
 * pre-signed URL transfers.
 *
 * Security invariants:
 * - withCredentials: false (never forwards SESSION cookie).
 * - Zero app interceptors (never attaches X-XSRF-TOKEN, Authorization, or backend headers).
 * - Never persists signed URLs or caches responses.
 */
export const storageClient = axios.create({
  withCredentials: false,
  timeout: 120_000,
});
