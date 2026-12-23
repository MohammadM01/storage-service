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
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: ApprovalStatus;
  role: UserRole;
  emailVerified: boolean;
  emailVerifiedAt?: string | null;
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
