import { apiClient } from "@/api/client";
import type { AuthUser, CredentialsInput, LoginResponse, RegisterResponse } from "./types";

export async function fetchCurrentUser(): Promise<AuthUser> {
  const res = await apiClient.get<AuthUser>("/api/v1/auth/me");
  return res.data;
}

export async function registerUser(input: CredentialsInput): Promise<RegisterResponse> {
  const res = await apiClient.post<RegisterResponse>("/api/v1/auth/register", {
    email: input.email.trim(),
    password: input.password,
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
