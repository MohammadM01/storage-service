export type UserRole = "USER" | "ADMIN";
export type ApprovalStatus = "PENDING_APPROVAL" | "APPROVED" | "REJECTED" | "SUSPENDED";

export interface AuthUser {
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: ApprovalStatus;
  role: UserRole;
  emailVerified: boolean;
  emailVerifiedAt?: string | null;
  createdAt?: string;
}

export interface CredentialsInput {
  email: string;
  password: string;
}

export interface RegisterInput {
  email: string;
}

export interface RegisterResponse {
  userId: string | null;
  email: string;
  accountStatus: string | null;
  approvalStatus: ApprovalStatus | null;
  emailVerified: boolean;
  verificationEmailSent: boolean;
  createdAt: string | null;
  message?: string | null;
}

export interface LoginResponse {
  userId: string | null;
  email: string | null;
  accountStatus: string | null;
  approvalStatus: ApprovalStatus | null;
  role: UserRole | null;
  emailVerified: boolean;
  emailVerifiedAt?: string | null;
  createdAt?: string | null;
  mfaRequired?: boolean;
  challengeId?: string | null;
  challengeExpiresAt?: string | null;
}

export interface ConfirmEmailResponse {
  verified: boolean;
  alreadyVerified: boolean;
  approvalStatus: ApprovalStatus;
  message: string;
}

export interface ResendEmailResponse {
  emailSent: boolean;
  alreadyVerified: boolean;
  cooldownSeconds: number;
  message: string;
}

export interface PasswordResetRequestResponse {
  message: string;
}

export interface PasswordResetConfirmResponse {
  reset: boolean;
  message: string;
}

export interface MfaAuditEvent {
  eventId: string;
  eventType: string;
  detailCode: string | null;
  occurredAt: string;
}

export interface MfaStatus {
  mfaAvailable: boolean;
  enabled: boolean;
  pendingEnrollment: boolean;
  pendingExpiresAt: string | null;
  remainingRecoveryCodes: number;
  enabledAt: string | null;
  recentEvents: MfaAuditEvent[];
}

export interface MfaEnrollmentStart {
  manualKey: string;
  otpauthUri: string;
  expiresAt: string;
}

export interface MfaRecoveryCodes {
  recoveryCodes: string[];
}

export type DeviceCategory = "DESKTOP" | "MOBILE" | "TABLET" | "UNKNOWN";
export type SessionAuthMethod = "PASSWORD" | "MFA_TOTP" | "MFA_RECOVERY_CODE";

export interface ActiveSessionItem {
  sessionId: string;
  current: boolean;
  browserName: string;
  browserVersion: string;
  osName: string;
  osVersion: string;
  deviceCategory: DeviceCategory;
  maskedIp: string;
  authMethod: SessionAuthMethod;
  loginAt: string;
  lastActivityAt: string;
  expiresAt: string;
}

export interface ActiveSessionsResponse {
  activeCount: number;
  sessions: ActiveSessionItem[];
}

export interface LoginHistoryItem {
  eventId: string;
  eventType: string;
  outcome: "SUCCESS" | "FAILURE" | "INFO";
  authMethod: SessionAuthMethod | null;
  browserName: string;
  osName: string;
  deviceCategory: DeviceCategory;
  maskedIp: string;
  failureCode: string | null;
  occurredAt: string;
}

export interface LoginHistoryPage {
  items: LoginHistoryItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface BulkRevokeResponse {
  revokedCount: number;
  currentSessionRevoked: boolean;
}
