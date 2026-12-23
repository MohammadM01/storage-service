import { apiClient } from "@/api/client";
import type {
  AuthUser,
  ConfirmEmailResponse,
  CredentialsInput,
  LoginResponse,
  PasswordResetConfirmResponse,
  PasswordResetRequestResponse,
  RegisterInput,
  RegisterResponse,
  ResendEmailResponse,
} from "./types";

export async function fetchCurrentUser(): Promise<AuthUser> {
  const res = await apiClient.get<AuthUser>("/api/v1/auth/me");
  return res.data;
}

export async function registerUser(input: RegisterInput): Promise<RegisterResponse> {
  const res = await apiClient.post<RegisterResponse>("/api/v1/auth/register", {
    email: input.email.trim(),
  });
  return res.data;
}

export async function loginUser(input: CredentialsInput): Promise<LoginResponse> {
  const res = await apiClient.post<LoginResponse>("/api/v1/auth/login", {
    email: input.email.trim(),
    password: input.password,
  });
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
