export type UserRole = "USER" | "ADMIN";
export type ApprovalStatus = "PENDING_APPROVAL" | "APPROVED" | "REJECTED" | "SUSPENDED";

export interface AuthUser {
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: ApprovalStatus;
  role: UserRole;
  createdAt?: string;
}

export interface CredentialsInput {
  email: string;
  password: string;
}

export interface RegisterResponse {
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: ApprovalStatus;
  createdAt: string;
}

export interface LoginResponse {
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: ApprovalStatus;
  role: UserRole;
}
