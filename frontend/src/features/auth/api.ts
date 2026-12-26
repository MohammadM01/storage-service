import { apiClient } from "@/api/client";
import { ApiClientError } from "@/lib/errors";
import type {
  ActiveSessionsResponse,
  AuthUser,
  BulkRevokeResponse,
  ConfirmEmailResponse,
  CredentialsInput,
  LoginHistoryPage,
  LoginResponse,
  MfaEnrollmentStart,
  MfaRecoveryCodes,
  MfaStatus,
  PasswordResetConfirmResponse,
  PasswordResetRequestResponse,
  RegisterInput,
  RegisterResponse,
  ResendEmailResponse,
} from "./types";

function backendUnavailableError(): ApiClientError {
  return new ApiClientError({
    status: 0,
    errorCode: "BACKEND_UNAVAILABLE",
    title: "Backend Unavailable",
    message:
      "The OBSTRIX backend API is not connected in this standalone demo deployment. Try the local demo workspace instead.",
  });
}

function isJsonRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export async function fetchCurrentUser(): Promise<AuthUser> {
  const res = await apiClient.get<AuthUser>("/api/v1/auth/me");
  if (
    !isJsonRecord(res.data) ||
    typeof res.data.userId !== "string" ||
    typeof res.data.email !== "string"
  ) {
    throw backendUnavailableError();
  }
  return res.data;
}

export async function registerUser(input: RegisterInput): Promise<RegisterResponse> {
  const res = await apiClient.post<RegisterResponse>("/api/v1/auth/register", {
    email: input.email.trim(),
  });
  if (!isJsonRecord(res.data) || typeof res.data.message !== "string") {
    throw backendUnavailableError();
  }
  return res.data;
}

export async function loginUser(input: CredentialsInput): Promise<LoginResponse> {
  const res = await apiClient.post<LoginResponse>("/api/v1/auth/login", {
    email: input.email.trim(),
    password: input.password,
  });
  if (!isJsonRecord(res.data) || (typeof res.data.userId !== "string" && !res.data.mfaRequired)) {
    throw backendUnavailableError();
  }
  return res.data;
}

export async function logoutUser(): Promise<void> {
  await apiClient.post("/api/v1/auth/logout");
}

export async function confirmEmailVerification(
  token: string,
  password: string
): Promise<ConfirmEmailResponse> {
  const res = await apiClient.post<ConfirmEmailResponse>(
    "/api/v1/auth/email-verification/confirm",
    { token, password }
  );
  return res.data;
}

export async function resendVerificationEmail(email?: string): Promise<ResendEmailResponse> {
  const body = email && email.trim().length > 0 ? { email: email.trim() } : {};
  const res = await apiClient.post<ResendEmailResponse>(
    "/api/v1/auth/email-verification/resend",
    body
  );
  return res.data;
}

export async function requestPasswordReset(email: string): Promise<PasswordResetRequestResponse> {
  const res = await apiClient.post<PasswordResetRequestResponse>(
    "/api/v1/auth/password-reset/request",
    { email: email.trim() }
  );
  return res.data;
}

export async function confirmPasswordReset(
  token: string,
  password: string
): Promise<PasswordResetConfirmResponse> {
  const res = await apiClient.post<PasswordResetConfirmResponse>(
    "/api/v1/auth/password-reset/confirm",
    { token, password }
  );
  return res.data;
}

export async function requestAccountDeletion(input: {
  password: string;
  otpCode?: string;
  recoveryCode?: string;
  confirmation: string;
}): Promise<{
  deletionScheduled: boolean;
  disabledAt: string;
  purgeAfter: string;
  sessionsRevoked: number;
  sharesRevoked: number;
  uploadsCancelled: number;
}> {
  const res = await apiClient.post("/api/v1/account/delete", input);
  return res.data;
}

export async function requestAccountRecovery(email: string): Promise<{ message: string }> {
  const res = await apiClient.post("/api/v1/auth/account-recovery/request", { email });
  return res.data;
}

export async function confirmAccountRecovery(input: {
  token: string;
  password: string;
  otpCode?: string;
  recoveryCode?: string;
}): Promise<{ recovered: boolean; message: string }> {
  const res = await apiClient.post("/api/v1/auth/account-recovery/confirm", input);
  return res.data;
}

export async function verifyMfaChallenge(input: {
  challengeId: string;
  otpCode?: string;
  recoveryCode?: string;
}): Promise<LoginResponse> {
  const res = await apiClient.post<LoginResponse>("/api/v1/auth/mfa/verify", input);
  return res.data;
}

export async function fetchMfaStatus(): Promise<MfaStatus> {
  const res = await apiClient.get<MfaStatus>("/api/v1/auth/mfa/status");
  return res.data;
}

export async function startMfaEnrollment(password: string): Promise<MfaEnrollmentStart> {
  const res = await apiClient.post<MfaEnrollmentStart>("/api/v1/auth/mfa/enroll/start", {
    password,
  });
  return res.data;
}

export async function confirmMfaEnrollment(otpCode: string): Promise<MfaRecoveryCodes> {
  const res = await apiClient.post<MfaRecoveryCodes>("/api/v1/auth/mfa/enroll/confirm", {
    otpCode,
  });
  return res.data;
}

export async function regenerateMfaRecoveryCodes(
  password: string,
  otpCode: string
): Promise<MfaRecoveryCodes> {
  const res = await apiClient.post<MfaRecoveryCodes>(
    "/api/v1/auth/mfa/recovery-codes/regenerate",
    { password, otpCode }
  );
  return res.data;
}

export async function disableMfa(input: {
  password: string;
  otpCode?: string;
  recoveryCode?: string;
}): Promise<void> {
  await apiClient.post("/api/v1/auth/mfa/disable", input);
}

export async function fetchActiveSessions(): Promise<ActiveSessionsResponse> {
  const res = await apiClient.get<ActiveSessionsResponse>("/api/v1/auth/sessions");
  return res.data;
}

export async function fetchLoginHistory(page = 1, size = 10): Promise<LoginHistoryPage> {
  const res = await apiClient.get<LoginHistoryPage>("/api/v1/auth/sessions/history", {
    params: { page, size },
  });
  return res.data;
}

export async function revokeSession(sessionId: string): Promise<void> {
  await apiClient.delete(`/api/v1/auth/sessions/${encodeURIComponent(sessionId)}`);
}

export async function revokeOtherSessions(input: {
  password: string;
  otpCode?: string;
  recoveryCode?: string;
}): Promise<BulkRevokeResponse> {
  const res = await apiClient.post<BulkRevokeResponse>("/api/v1/auth/sessions/revoke-others", input);
  return res.data;
}

export async function revokeAllSessions(input: {
  password: string;
  otpCode?: string;
  recoveryCode?: string;
}): Promise<BulkRevokeResponse> {
  const res = await apiClient.post<BulkRevokeResponse>("/api/v1/auth/sessions/revoke-all", input);
  return res.data;
}
