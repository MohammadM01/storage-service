import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { useLocation } from "react-router-dom";
import { IS_STANDALONE_DEMO } from "@/lib/runtimeMode";
import { clearCsrfToken, refreshCsrfToken, setUnauthorizedHandler } from "@/api/client";
import { resetPrefetchCache } from "@/lib/prefetch";
import { clearAllAccountSearchState } from "@/features/search/searchHistory";
import { ApiClientError } from "@/lib/errors";
import { fetchCurrentUser, loginUser, logoutUser, registerUser, verifyMfaChallenge } from "./api";
import type { AuthUser, CredentialsInput, RegisterInput, RegisterResponse } from "./types";

type AuthStatus = "loading" | "authenticated" | "unauthenticated";

export type LoginOutcome =
  | { kind: "authenticated"; user: AuthUser }
  | { kind: "mfa_required"; challengeId: string; expiresAt: string | null };

interface AuthContextValue {
  user: AuthUser | null;
  status: AuthStatus;
  login: (input: CredentialsInput) => Promise<LoginOutcome>;
  completeMfaLogin: (input: {
    challengeId: string;
    otpCode?: string;
    recoveryCode?: string;
  }) => Promise<AuthUser>;
  register: (input: RegisterInput) => Promise<RegisterResponse>;
  logout: () => Promise<void>;
  refreshUser: () => Promise<AuthUser | null>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const location = useLocation();
  const isGuestRoute =
    IS_STANDALONE_DEMO ||
    location.pathname === "/demo" ||
    location.pathname.startsWith("/demo/") ||
    location.pathname.startsWith("/s/");
  const [user, setUser] = useState<AuthUser | null>(null);
  const [status, setStatus] = useState<AuthStatus>("loading");
  const lastUserIdRef = useRef<string | null>(null);
  const checkedAuthRef = useRef(false);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const clearSessionState = useCallback(() => {
    setUser(null);
    setStatus("unauthenticated");
    lastUserIdRef.current = null;
    resetPrefetchCache();
    clearAllAccountSearchState();
    queryClient.clear();
  }, [queryClient]);

  // Restore server-side session on page load/refresh. Skip completely while browsing
  // the browser-local /demo guest workspace so zero cloud auth/CSRF calls fire!
  useEffect(() => {
    if (isGuestRoute) {
      if (!checkedAuthRef.current) {
        setStatus("unauthenticated");
      }
      return;
    }
    if (checkedAuthRef.current) return;
    checkedAuthRef.current = true;
    (async () => {
      try {
        const current = await fetchCurrentUser();
        if (!mountedRef.current) return;
        setUser(current);
        lastUserIdRef.current = current.userId;
        setStatus("authenticated");
        void refreshCsrfToken().catch(() => {});
      } catch (err) {
        if (!mountedRef.current) return;
        setUser(null);
        setStatus("unauthenticated");
        if (err instanceof ApiClientError && err.status !== 401 && err.status !== 0) {
          toast.error(err.message);
        }
        // Do NOT eagerly fetch CSRF on unauthenticated page loads (avoids creating empty
        // SPRING_SESSION rows in PostgreSQL before user submits a form). apiClient fetches
        // CSRF automatically on the first mutating request (login/register/reset).
      }
    })();
  }, [isGuestRoute]);

  // Handle mid-session 401 expiration or immediate suspension revocation cleanly.
  useEffect(() => {
    setUnauthorizedHandler((err) => {
      if (lastUserIdRef.current !== null) {
        if (err?.errorCode === "ACCOUNT_SUSPENDED") {
          toast.error("Your account has been suspended by an administrator.");
        } else if (err?.errorCode === "ACCOUNT_REJECTED") {
          toast.error("Your registration request was not approved.");
        } else if (err?.errorCode === "SESSION_REVOKED") {
          toast.info("This device session was signed out remotely. Please sign in again.");
        } else {
          toast.info("Your session has expired. Please sign in again.");
        }
      }
      clearSessionState();
      clearCsrfToken();
      void refreshCsrfToken().catch(() => {});
    });
    return () => setUnauthorizedHandler(null);
  }, [clearSessionState]);

  const finalizeAuthenticatedSession = useCallback(
    async (nextUserId: string | null, profileHint?: AuthUser | null): Promise<AuthUser> => {
      // Session ID rotated and pre-login CSRF token invalidated — refresh CSRF in background
      // (mutations automatically await refreshCsrfToken via axios interceptor if in flight).
      clearCsrfToken();
      if (lastUserIdRef.current && nextUserId && lastUserIdRef.current !== nextUserId) {
        clearAllAccountSearchState();
        queryClient.clear();
      }
      if (profileHint) {
        setUser(profileHint);
        lastUserIdRef.current = profileHint.userId;
        setStatus("authenticated");
        void refreshCsrfToken().catch(() => {});
        return profileHint;
      }
      const [profile] = await Promise.all([
        fetchCurrentUser(),
        refreshCsrfToken().catch(() => ""),
      ]);
      setUser(profile);
      lastUserIdRef.current = profile.userId;
      setStatus("authenticated");
      return profile;
    },
    [queryClient]
  );

  const login = useCallback(
    async (input: CredentialsInput): Promise<LoginOutcome> => {
      const result = await loginUser(input);
      if (result.mfaRequired && result.challengeId) {
        // Challenge session created server-side; NO full session exists yet.
        return {
          kind: "mfa_required",
          challengeId: result.challengeId,
          expiresAt: result.challengeExpiresAt ?? null,
        };
      }
      const profileHint: AuthUser | null =
        result.userId && result.email && result.accountStatus && result.approvalStatus && result.role
          ? {
              userId: result.userId,
              email: result.email,
              accountStatus: result.accountStatus,
              approvalStatus: result.approvalStatus,
              role: result.role,
              emailVerified: Boolean(result.emailVerified),
              emailVerifiedAt: result.emailVerifiedAt ?? null,
              createdAt: result.createdAt ?? undefined,
            }
          : null;
      const profile = await finalizeAuthenticatedSession(result.userId, profileHint);
      return { kind: "authenticated", user: profile };
    },
    [finalizeAuthenticatedSession]
  );

  const completeMfaLogin = useCallback(
    async (input: { challengeId: string; otpCode?: string; recoveryCode?: string }): Promise<AuthUser> => {
      const result = await verifyMfaChallenge(input);
      return finalizeAuthenticatedSession(result.userId);
    },
    [finalizeAuthenticatedSession]
  );

  const register = useCallback(async (input: RegisterInput): Promise<RegisterResponse> => {
    return registerUser(input);
  }, []);

  const refreshUser = useCallback(async (): Promise<AuthUser | null> => {
    try {
      const current = await fetchCurrentUser();
      setUser(current);
      lastUserIdRef.current = current.userId;
      setStatus("authenticated");
      return current;
    } catch (err) {
      if (err instanceof ApiClientError && err.status === 401) {
        clearSessionState();
        clearCsrfToken();
        void refreshCsrfToken().catch(() => {});
        return null;
      }
      throw err;
    }
  }, [clearSessionState]);

  const logout = useCallback(async () => {
    try {
      await logoutUser();
    } catch {
      // Even if session already expired server-side, clear local state safely.
    } finally {
      clearSessionState();
      clearCsrfToken();
      await refreshCsrfToken().catch(() => {});
    }
  }, [clearSessionState]);

  return (
    <AuthContext.Provider value={{ user, status, login, completeMfaLogin, register, logout, refreshUser }}>
      {children}
    </AuthContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useAuth() {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth must be used within AuthProvider");
  return ctx;
}
