import axios from "axios";

export interface ProblemFieldError {
  field: string;
  message: string;
}

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  errorCode?: string;
  correlationId?: string;
  errors?: ProblemFieldError[];
}

export class ApiClientError extends Error {
  readonly status: number;
  readonly errorCode: string;
  readonly title: string;
  readonly correlationId?: string;
  readonly fieldErrors: ProblemFieldError[];
  readonly retryAfterSeconds?: number;

  constructor(params: {
    status: number;
    errorCode: string;
    title: string;
    message: string;
    correlationId?: string;
    fieldErrors?: ProblemFieldError[];
    retryAfterSeconds?: number;
  }) {
    super(params.message);
    this.name = "ApiClientError";
    this.status = params.status;
    this.errorCode = params.errorCode;
    this.title = params.title;
    this.correlationId = params.correlationId;
    this.fieldErrors = params.fieldErrors ?? [];
    this.retryAfterSeconds = params.retryAfterSeconds;
  }

  get isCsrfError(): boolean {
    return this.status === 403 && this.errorCode === "CSRF_INVALID";
  }

  get isRetryable(): boolean {
    // Configuration-paused scanner rejections must never auto-retry.
    if (this.errorCode === "SCANNER_UNAVAILABLE") {
      return false;
    }
    if (this.status === 0 || this.status === 408 || this.status === 429 || this.status === 502 || this.status === 503 || this.status === 504) {
      return true;
    }
    return this.errorCode === "STORAGE_UNAVAILABLE" || this.errorCode === "NETWORK_ERROR";
  }
}

const ERROR_MESSAGES: Record<string, string> = {
  UNAUTHORIZED: "Your session has expired. Please sign in again.",
  INVALID_CREDENTIALS: "Invalid email or password.",
  ACCOUNT_PENDING_APPROVAL: "Your account is under review. An administrator must approve it before you can access OBSTRIX.",
  ACCOUNT_REJECTED: "Your registration request was not approved by an administrator.",
  ACCOUNT_SUSPENDED: "Your account has been suspended by an administrator. Access is currently restricted.",
  EMAIL_NOT_VERIFIED: "Please verify your email address before accessing OBSTRIX storage.",
  INVALID_OR_EXPIRED_TOKEN: "This verification link is invalid, has already been used, or has expired. Please request a new one.",
  RESEND_COOLDOWN: "Please wait a moment before requesting another verification email.",
  RESEND_LIMIT_EXCEEDED: "Hourly verification email limit reached. Please try again later.",
  EMAIL_DELIVERY_UNAVAILABLE: "We could not send the verification email right now. Please try again shortly.",
  REGISTRATION_QUEUE_FULL: "The pending registration queue is currently full. Please try again later.",
  PLATFORM_STORAGE_LIMIT_REACHED: "The platform storage budget is currently full. Please contact an administrator.",
  QUOTA_BELOW_USAGE: "Storage quota cannot be reduced below currently used and reserved bytes.",
  CANNOT_SUSPEND_SELF: "You cannot suspend your own administrator account.",
  LAST_ADMIN_PROTECTION: "Cannot suspend the last active approved administrator account.",
  CSRF_INVALID: "Your security token expired. Please try your action again.",
  FORBIDDEN: "You do not have permission to perform this action.",
  ACCOUNT_DISABLED: "This account is currently disabled.",
  DUPLICATE_EMAIL: "An account with this email address already exists.",
  VALIDATION_FAILED: "Please review the highlighted fields and try again.",
  FILE_NOT_FOUND: "This file could not be found or is no longer available.",
  VERSION_NOT_FOUND: "This file version could not be found or is no longer available.",
  VERSION_UNAVAILABLE: "This version is no longer retained and cannot be downloaded or restored.",
  SHARE_NOT_FOUND: "This sharing link could not be found.",
  SHARE_UNAVAILABLE: "This sharing link is expired, revoked, or no longer available.",
  DUPLICATE_FILENAME: "A file with this name already exists. Choose Keep both, Upload as new version, or rename it.",
  IDEMPOTENCY_CONFLICT: "This upload key conflicts with a different file request.",
  UPLOAD_IN_PROGRESS: "An identical upload is already in progress.",
  IDEMPOTENCY_KEY_EXHAUSTED: "That previous upload has ended. Start a new upload attempt.",
  UNSUPPORTED_DUPLICATE_POLICY: "That duplicate filename option is not supported for this request.",
  CONCURRENT_UPLOAD_LIMIT: "You already have 3 active uploads. Wait for one to finish.",
  PRECONDITION_FAILED: "This file was updated elsewhere. Refresh and try again.",
  INVALID_FILENAME: "The filename contains unsupported characters or path segments.",
  EXTENSION_CHANGE_NOT_ALLOWED: "Renaming cannot change the file extension because content was verified for the original type.",
  TRASH_EXPIRED: "This file passed its 7-day recycle bin retention period and can no longer be restored.",
  INVALID_FILE_STATE: "This file cannot perform that action in its current state.",
  INVALID_FILE_SIZE: "The file size must be between 1 byte and 1 GiB.",
  PAYLOAD_TOO_LARGE: "This file exceeds the maximum upload limit (1 GiB).",
  UPLOAD_NOT_FOUND: "This upload session could not be found.",
  UPLOAD_EXPIRED: "This upload session expired after 24 hours of inactivity.",
  UPLOAD_STATE_CONFLICT: "This upload session changed state. Refresh to view its current status.",
  PART_CONFLICT: "This chunk conflicts with a previously uploaded chunk from another file.",
  INCOMPLETE_MANIFEST: "Some file chunks are still missing or invalid. Resume the upload to reconcile.",
  INVALID_PART_NUMBER: "Invalid upload chunk number.",
  DIRECT_TRANSFER_DISABLED: "Direct storage transfer is unavailable; falling back to proxied transfer.",
  DIRECT_TRANSFER_REQUIRED: "Direct upload to object storage is required in this environment.",
  UNSUPPORTED_MEDIA_TYPE: "This file type or content signature is not supported.",
  INVALID_ARCHIVE_STRUCTURE: "This Office document failed security or structure validation.",
  IMAGE_DIMENSIONS_EXCEEDED: "This image has invalid or excessively large dimensions.",
  MALWARE_DETECTED: "Malware detected. The file was quarantined, rejected, and scheduled for permanent removal.",
  SCAN_LIMIT_EXCEEDED: "This file exceeded malware scanner inspection limits and was rejected.",
  SCANNER_UNAVAILABLE: "Malware scanning is unavailable in this deployment, so new cloud uploads are paused. Nothing was uploaded or quarantined.",
  SANDBOX_QUOTA_EXHAUSTED: "The malware scanner monthly free-tier allowance is exhausted. New cloud uploads are paused until reset; nothing was uploaded or quarantined.",
  SCAN_TIMEOUT: "Security scan timed out. Your file remains quarantined for retry.",
  SIGNATURES_STALE: "Security scanner definitions are out of date. Uploads remain quarantined until updated.",
  INCONCLUSIVE_RESULT: "Security scan returned an inconclusive result. The file remains quarantined.",
  SCAN_FAILED: "Security scan failed. The file was rejected and scheduled for cleanup.",
  STORAGE_CAP_EXCEEDED: "Storage provider daily download/bandwidth cap reached. Wait for reset (00:00 UTC) or raise the bucket cap, then retry.",
  VERIFY_GET_ACCESS_DENIED: "Storage denied reading the uploaded file for verification (check bucket key permissions or daily B2 bandwidth cap).",
  VERIFY_GET_TRANSIENT_FAILURE: "Temporary storage error while verifying the uploaded file. Please retry shortly.",
  QUOTA_EXCEEDED: "You do not have enough available storage quota for this upload.",
  SIZE_MISMATCH: "The uploaded file size did not match the expected size.",
  CHECKSUM_MISMATCH: "File integrity verification failed. Please retry the upload.",
  RATE_LIMIT_EXCEEDED: "Too many requests. Please wait a moment before trying again.",
  RATE_LIMITER_UNAVAILABLE: "Request throttling is temporarily unavailable. Please retry in a moment.",
  MFA_ALREADY_ENABLED: "Two-factor authentication is already enabled on this account.",
  MFA_NOT_ENABLED: "Two-factor authentication is not currently enabled.",
  MFA_NO_PENDING_ENROLLMENT: "Start two-factor setup first before verifying a code.",
  MFA_ENROLLMENT_EXPIRED: "Your two-factor setup session expired. Please start again.",
  MFA_NOT_ELIGIBLE: "Only verified, approved, active accounts can manage two-factor authentication.",
  MFA_UNAVAILABLE: "Two-factor authentication is not available in this environment.",
  INVALID_OTP: "The 6-digit authenticator code is invalid or was already used.",
  INVALID_RECOVERY_CODE: "The recovery code is invalid or has already been used.",
  INVALID_MFA_CHALLENGE: "Your sign-in verification challenge expired or is invalid. Please sign in again.",
  MFA_CHALLENGE_LOCKED: "Too many failed attempts. Please sign in again to start a new challenge.",
  INVALID_MFA_REQUEST: "Provide either a 6-digit authenticator code or a recovery code.",
  SESSION_NOT_FOUND: "This session could not be found or has already ended.",
  SESSION_REVOKED: "This device session was signed out. Please sign in again.",
  USE_NORMAL_LOGOUT: "Use the standard Sign out button to end your current device session.",
  STORAGE_UNAVAILABLE: "Storage service temporarily unavailable. Please try again shortly.",
  DIRECT_STORAGE_FAILED: "Upload interrupted while transferring to storage. Retry to continue.",
  UPLOAD_TIMEOUT: "Upload timed out before completing. Retry to continue.",
  INTERNAL_ERROR: "Something went wrong on our side. Please try again.",
};

function withReferenceId(baseMessage: string, errorCode: string, correlationId?: string): string {
  if (
    correlationId &&
    (errorCode === "INTERNAL_ERROR" || errorCode === "UNKNOWN_ERROR" || errorCode.startsWith("HTTP_5"))
  ) {
    return `${baseMessage} (Reference: ${correlationId.slice(0, 12)})`;
  }
  return baseMessage;
}

export function toApiClientError(err: unknown): ApiClientError {
  if (err instanceof ApiClientError) return err;

  if (axios.isAxiosError(err)) {
    if (err.code === "ERR_CANCELED") {
      return new ApiClientError({
        status: 0,
        errorCode: "CANCELED",
        title: "Canceled",
        message: "Request was canceled.",
      });
    }

    if (!err.response) {
      return new ApiClientError({
        status: 0,
        errorCode: "NETWORK_ERROR",
        title: "Network Error",
        message: "Unable to reach the OBSTRIX server. Check your connection and try again.",
      });
    }

    const status = err.response.status;
    const rawRetry = err.response.headers?.["retry-after"];
    const retryAfterSeconds = rawRetry ? Number.parseInt(String(rawRetry), 10) : undefined;
    const data = err.response.data as ProblemDetail | undefined;

    if (data && typeof data === "object" && (data.errorCode || data.detail || data.title)) {
      const code = data.errorCode ?? `HTTP_${status}`;
      const base = ERROR_MESSAGES[code] ?? data.detail ?? "The request could not be completed.";
      return new ApiClientError({
        status,
        errorCode: code,
        title: data.title ?? "Request Failed",
        message: withReferenceId(base, code, data.correlationId),
        correlationId: data.correlationId,
        fieldErrors: Array.isArray(data.errors) ? data.errors : [],
        retryAfterSeconds: Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : undefined,
      });
    }

      const message =
        status === 401
          ? ERROR_MESSAGES.UNAUTHORIZED
          : status === 403
            ? ERROR_MESSAGES.FORBIDDEN
            : status >= 500
              ? ERROR_MESSAGES.INTERNAL_ERROR
              : "The request could not be completed.";
      return new ApiClientError({
        status,
        errorCode: `HTTP_${status}`,
        title: `Error ${status}`,
        message: withReferenceId(message, `HTTP_${status}`, undefined),
        retryAfterSeconds: Number.isFinite(retryAfterSeconds) ? retryAfterSeconds : undefined,
      });
  }

  return new ApiClientError({
    status: 0,
    errorCode: "UNKNOWN_ERROR",
    title: "Unexpected Error",
    message: err instanceof Error ? err.message : "An unexpected error occurred.",
  });
}

/**
 * When a Blob download fails with RFC 9457 Problem Details JSON, decode it into ApiClientError.
 */
export async function parseBlobApiError(err: unknown): Promise<ApiClientError> {
  if (axios.isAxiosError(err) && err.response?.data instanceof Blob) {
    const contentType = err.response.data.type || String(err.response.headers?.["content-type"] ?? "");
    if (contentType.includes("json") || contentType.includes("problem")) {
      try {
        const text = await err.response.data.text();
        const parsed = JSON.parse(text) as ProblemDetail;
        const status = err.response.status;
        const code = parsed.errorCode ?? `HTTP_${status}`;
        return new ApiClientError({
          status,
          errorCode: code,
          title: parsed.title ?? "Download Failed",
          message: ERROR_MESSAGES[code] ?? parsed.detail ?? "Failed to download file.",
          correlationId: parsed.correlationId,
        });
      } catch {
        // fall back to generic parsing
      }
    }
  }
  return toApiClientError(err);
}
