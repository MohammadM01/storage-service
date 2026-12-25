import { apiClient } from "@/api/client";
import { toApiClientError } from "@/lib/errors";
import {
  MAX_CSV_PREVIEW_BYTES,
  MAX_OFFICE_SOURCE_BYTES,
  MAX_TEXT_PREVIEW_BYTES,
} from "./previewUtils";
import type { PreviewItem, ResolvedPreviewUrl } from "./types";

interface PreviewUrlResponse {
  downloadUrl: string;
  method: string;
  expiresAt: string;
  filename: string;
  contentType: string;
  sizeBytes: number;
}

/**
 * Resolves a short-lived inline preview URL for binary preview formats (image, PDF, video).
 * Prefers SigV4 pre-signed GET URLs when enabled, falling back cleanly to the authenticated
 * streaming preview endpoint (which also supports HTTP 206 Range requests).
 */
export async function resolveBinaryPreviewUrl(
  item: PreviewItem,
  options?: { recordAccess?: boolean; renewal?: boolean; signal?: AbortSignal }
): Promise<ResolvedPreviewUrl> {
  if (item.source === "guest") {
    if (!item.getBlob) throw new Error("Local demo file data is unavailable.");
    const blob = await item.getBlob();
    if (!blob) throw new Error("This local demo file is no longer available on this device.");
    const objectUrl = URL.createObjectURL(blob);
    return {
      url: objectUrl,
      mode: "blob",
      contentType: item.contentType || blob.type || "application/octet-stream",
      revoke: () => URL.revokeObjectURL(objectUrl),
    };
  }

  if (item.source === "shared") {
    return {
      url: `/api/v1/shared-with-me/files/${item.id}/preview`,
      mode: "proxied",
      contentType: item.contentType,
    };
  }

  const versionQuery = item.versionId ? `?versionId=${encodeURIComponent(item.versionId)}` : "";
  const renewalParam = options?.renewal
    ? `${versionQuery ? "&" : "?"}renewal=true`
    : "";
  try {
    const res = await apiClient.post<PreviewUrlResponse>(
      `/api/v1/files/${item.id}/preview-url${versionQuery}${renewalParam}`,
      item.versionId ? { versionId: item.versionId } : undefined,
      { signal: options?.signal }
    );
    return {
      url: res.data.downloadUrl,
      mode: "presigned",
      expiresAt: res.data.expiresAt,
      contentType: res.data.contentType || item.contentType,
    };
  } catch (err) {
    const apiErr = toApiClientError(err);
    if (options?.signal?.aborted) throw err;
    if (apiErr.errorCode !== "DIRECT_TRANSFER_DISABLED") {
      throw apiErr;
    }
  }

  const params = new URLSearchParams();
  if (item.versionId) params.set("versionId", item.versionId);
  if (options?.recordAccess && !options?.renewal) params.set("recordAccess", "true");
  const qs = params.toString() ? `?${params.toString()}` : "";
  return {
    url: `/api/v1/files/${item.id}/preview${qs}`,
    mode: "proxied",
    contentType: item.contentType,
  };
}

/**
 * Fetches a bounded slice of a TXT or CSV file using HTTP Range requests when supported
 * so oversized files never load completely into browser memory.
 */
export async function fetchBoundedText(
  item: PreviewItem,
  maxBytes: number = Math.max(MAX_TEXT_PREVIEW_BYTES, MAX_CSV_PREVIEW_BYTES),
  options?: { recordAccess?: boolean; signal?: AbortSignal }
): Promise<{ text: string; truncated: boolean }> {
  if (item.source === "guest") {
    if (!item.getBlob) throw new Error("Local demo file data is unavailable.");
    const blob = await item.getBlob();
    if (!blob) throw new Error("This local demo file is no longer available on this device.");
    const truncated = blob.size > maxBytes;
    const slice = truncated ? blob.slice(0, maxBytes) : blob;
    const buf = await slice.arrayBuffer();
    return {
      text: new TextDecoder("utf-8", { fatal: false }).decode(buf),
      truncated,
    };
  }

  const params = new URLSearchParams();
  if (item.versionId) params.set("versionId", item.versionId);
  if (options?.recordAccess) params.set("recordAccess", "true");
  const qs = params.toString() ? `?${params.toString()}` : "";

  const basePath =
    item.source === "shared"
      ? `/api/v1/shared-with-me/files/${item.id}/preview`
      : `/api/v1/files/${item.id}/preview${qs}`;

  const truncated = item.sizeBytes > maxBytes;
  const headers: Record<string, string> = {};
  if (truncated) {
    headers.Range = `bytes=0-${maxBytes - 1}`;
  }
  const res = await apiClient.get<ArrayBuffer>(basePath, {
    responseType: "arraybuffer",
    headers,
    signal: options?.signal,
  });
  const buf = res.data;
  const sliced = buf.byteLength > maxBytes ? buf.slice(0, maxBytes) : buf;
  return {
    text: new TextDecoder("utf-8", { fatal: false }).decode(sliced),
    truncated: truncated || buf.byteLength > maxBytes,
  };
}

/**
 * Fetches a bounded DOCX/XLSX blob for safe lazy client-side read-only extraction.
 */
export async function fetchBoundedOfficeBlob(
  item: PreviewItem,
  options?: { recordAccess?: boolean; signal?: AbortSignal }
): Promise<Blob> {
  if (item.sizeBytes > MAX_OFFICE_SOURCE_BYTES) {
    throw new Error("Document is too large for safe in-browser preview. Please download to view.");
  }
  if (item.source === "guest") {
    if (!item.getBlob) throw new Error("Local demo file data is unavailable.");
    const blob = await item.getBlob();
    if (!blob) throw new Error("This local demo file is no longer available on this device.");
    return blob;
  }

  const params = new URLSearchParams();
  if (item.versionId) params.set("versionId", item.versionId);
  if (options?.recordAccess) params.set("recordAccess", "true");
  const qs = params.toString() ? `?${params.toString()}` : "";

  const officePath =
    item.source === "shared"
      ? `/api/v1/shared-with-me/files/${item.id}/preview`
      : `/api/v1/files/${item.id}/preview${qs}`;

  const res = await apiClient.get<Blob>(officePath, {
    responseType: "blob",
    signal: options?.signal,
  });
  return res.data;
}
