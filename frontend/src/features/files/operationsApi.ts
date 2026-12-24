import { apiClient } from "@/api/client";
import type { FolderDetails } from "./foldersApi";

export type EntryType = "FILE" | "FOLDER";
export type ConflictPolicy = "KEEP_BOTH" | "SKIP" | "REPLACE";
export type BulkOperationType = "MOVE" | "COPY" | "DELETE" | "RESTORE";
export type BulkOperationState =
  | "QUEUED"
  | "RUNNING"
  | "COMPLETED"
  | "PARTIALLY_COMPLETED"
  | "FAILED"
  | "CANCELLING"
  | "CANCELLED";

export interface OperationTarget {
  entryType: EntryType;
  id: string;
}

export interface OperationItemResult {
  itemId: string;
  entryType: EntryType;
  sourceId: string;
  sourceName: string | null;
  itemState: "PENDING" | "CLAIMED" | "COMPLETED" | "SKIPPED" | "FAILED" | "CANCELLED";
  resultId: string | null;
  resultName: string | null;
  errorCode: string | null;
  errorMessage: string | null;
}

export interface OperationResult {
  operationId: string;
  operationType: BulkOperationType;
  operationState: BulkOperationState;
  executionMode: "SYNC" | "ASYNC";
  destinationFolderId: string | null;
  conflictPolicy: ConflictPolicy;
  totalItems: number;
  completedItems: number;
  skippedItems: number;
  failedItems: number;
  cancelledItems: number;
  errorSummary: string | null;
  createdAt: string;
  completedAt: string | null;
  items: OperationItemResult[];
}

export interface FolderTreePage {
  items: FolderDetails[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  hasMore: boolean;
}

export interface MoveCopyPayload {
  items: OperationTarget[];
  destinationFolderId: string | null;
  conflictPolicy: ConflictPolicy;
  idempotencyKey?: string;
}

export const OPERATIONS_QUERY_KEY = ["bulk-operations"] as const;

export function isOperationActive(op: OperationResult): boolean {
  return (
    op.operationState === "QUEUED" ||
    op.operationState === "RUNNING" ||
    op.operationState === "CANCELLING"
  );
}

export async function listChildFoldersPage(
  parentId: string | null,
  page = 1,
  size = 50
): Promise<FolderTreePage> {
  const res = await apiClient.get<FolderTreePage>("/api/v1/folders/tree", {
    params: { parentId: parentId ?? undefined, page, size },
  });
  return res.data;
}

export async function moveItems(payload: MoveCopyPayload): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>("/api/v1/operations/move", payload, {
    headers: payload.idempotencyKey ? { "Idempotency-Key": payload.idempotencyKey } : undefined,
  });
  return res.data;
}

export async function copyItems(payload: MoveCopyPayload): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>("/api/v1/operations/copy", payload, {
    headers: payload.idempotencyKey ? { "Idempotency-Key": payload.idempotencyKey } : undefined,
  });
  return res.data;
}

export async function bulkSoftDelete(items: OperationTarget[]): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>("/api/v1/operations/delete", { items });
  return res.data;
}

export async function bulkRestore(items: OperationTarget[]): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>("/api/v1/operations/restore", { items });
  return res.data;
}

export async function getOperation(operationId: string): Promise<OperationResult> {
  const res = await apiClient.get<OperationResult>(`/api/v1/operations/${operationId}`);
  return res.data;
}

export async function listRecentOperations(): Promise<OperationResult[]> {
  const res = await apiClient.get<OperationResult[]>("/api/v1/operations");
  return res.data;
}

export async function cancelOperation(operationId: string): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>(`/api/v1/operations/${operationId}/cancel`);
  return res.data;
}

export async function retryOperation(operationId: string): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>(`/api/v1/operations/${operationId}/retry`);
  return res.data;
}

export async function advanceOperation(operationId: string): Promise<OperationResult> {
  const res = await apiClient.post<OperationResult>(`/api/v1/operations/${operationId}/advance`);
  return res.data;
}

export function generateIdempotencyKey(): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `op-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
}
