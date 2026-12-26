import axios, { type InternalAxiosRequestConfig } from "axios";
import { ApiClientError, toApiClientError } from "@/lib/errors";

const MUTATING_METHODS = new Set(["post", "put", "patch", "delete"]);

// In-memory CSRF state only — NEVER stored in localStorage/sessionStorage.
let csrfHeaderName = "X-XSRF-TOKEN";
let csrfToken: string | null = null;
let csrfPromise: Promise<string> | null = null;

type UnauthorizedHandler = (error?: ApiClientError) => void;
let onUnauthorized: UnauthorizedHandler | null = null;

export function setUnauthorizedHandler(handler: UnauthorizedHandler | null) {
  onUnauthorized = handler;
}

export function clearCsrfToken() {
  csrfToken = null;
  csrfPromise = null;
}

export function getCsrfHeaderName(): string {
  return csrfHeaderName;
}

export function getCsrfToken(): string | null {
  return csrfToken;
}

export const apiClient = axios.create({
  baseURL: "",
  withCredentials: true,
  headers: {
    Accept: "application/json",
  },
});

export async function refreshCsrfToken(): Promise<string> {
  if (csrfPromise) return csrfPromise;
  csrfPromise = (async () => {
    try {
      const response = await apiClient.get<{
        headerName: string;
        parameterName: string;
        token: string;
      }>("/api/v1/auth/csrf", {
        headers: { "Cache-Control": "no-store" },
      });
      if (
        typeof response.data !== "object" ||
        response.data === null ||
        typeof response.data.token !== "string" ||
        response.data.token.length === 0
      ) {
        throw new ApiClientError({
          status: 0,
          errorCode: "BACKEND_UNAVAILABLE",
          title: "Backend Unavailable",
          message: "The OBSTRIX backend API is not connected in this standalone deployment.",
        });
      }
      csrfHeaderName = response.data.headerName || "X-XSRF-TOKEN";
      csrfToken = response.data.token;
      return csrfToken;
    } finally {
      csrfPromise = null;
    }
  })();
  return csrfPromise;
}

apiClient.interceptors.request.use(async (config: InternalAxiosRequestConfig) => {
  const method = (config.method ?? "get").toLowerCase();
  if (MUTATING_METHODS.has(method)) {
    const token = csrfToken ?? (await refreshCsrfToken());
    config.headers.set(csrfHeaderName, token);
  }
  return config;
});

apiClient.interceptors.response.use(
  (response) => response,
  async (error) => {
    const apiErr = toApiClientError(error);
    const requestUrl = String(error?.config?.url ?? "");

    // Refresh CSRF token on 403 CSRF_INVALID without blindly retrying mutating requests!
    if (apiErr.isCsrfError) {
      clearCsrfToken();
      void refreshCsrfToken().catch(() => {});
    }

    // Notify auth layer on 401 for protected endpoints (never loop on login/me bootstrap or public shares).
    if (
      apiErr.status === 401 &&
      !requestUrl.includes("/api/v1/auth/login") &&
      !requestUrl.includes("/api/v1/auth/register") &&
      !requestUrl.includes("/api/v1/auth/me") &&
      !requestUrl.includes("/api/v1/public/shares/")
    ) {
      onUnauthorized?.(apiErr);
    }

    return Promise.reject(apiErr);
  }
);
