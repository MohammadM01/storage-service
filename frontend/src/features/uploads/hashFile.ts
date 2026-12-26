const MAX_SUBTLE_BLOB_BYTES = 64 * 1024 * 1024;

function bufToHex(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  let hex = "";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

/**
 * Computes SHA-256 of a bounded blob/part (<= 64 MiB) using hardware-accelerated Web Crypto
 * `crypto.subtle.digest` (4x–8x faster than JS workers with zero Worker spawn overhead).
 * Falls back cleanly to the Web Worker when Web Crypto is unavailable or blob is larger.
 */
export async function computeBlobSha256Fast(
  blob: Blob,
  options: { signal?: AbortSignal } = {}
): Promise<string> {
  if (options.signal?.aborted) {
    throw new DOMException("SHA-256 calculation aborted", "AbortError");
  }
  if (
    blob.size <= MAX_SUBTLE_BLOB_BYTES &&
    typeof crypto !== "undefined" &&
    crypto.subtle &&
    typeof crypto.subtle.digest === "function"
  ) {
    const ab = await blob.arrayBuffer();
    if (options.signal?.aborted) {
      throw new DOMException("SHA-256 calculation aborted", "AbortError");
    }
    const digest = await crypto.subtle.digest("SHA-256", ab);
    return bufToHex(digest);
  }
  return computeFileSha256(blob, options);
}

/**
 * Computes a lowercase 64-char hex SHA-256 digest of a Blob/File incrementally inside a Web Worker
 * using bounded 4 MiB File.slice() chunks — never blocks the UI thread or buffers 1 GiB in memory.
 */
export function computeFileSha256(
  file: Blob,
  options: {
    signal?: AbortSignal;
    onProgress?: (bytesHashed: number, totalBytes: number) => void;
  } = {}
): Promise<string> {
  return new Promise((resolve, reject) => {
    const id = `${Date.now()}-${Math.random().toString(36).slice(2)}`;
    const worker = new Worker(new URL("./sha256.worker.ts", import.meta.url), {
      type: "module",
    });

    const cleanup = () => {
      options.signal?.removeEventListener("abort", onAbort);
      worker.terminate();
    };

    const onAbort = () => {
      worker.postMessage({ type: "cancel", id });
      cleanup();
      reject(new DOMException("SHA-256 calculation aborted", "AbortError"));
    };

    if (options.signal?.aborted) {
      cleanup();
      reject(new DOMException("SHA-256 calculation aborted", "AbortError"));
      return;
    }
    options.signal?.addEventListener("abort", onAbort, { once: true });

    worker.onmessage = (event: MessageEvent) => {
      const data = event.data as {
        type: "progress" | "done" | "error" | "cancelled";
        id: string;
        bytesHashed?: number;
        totalBytes?: number;
        sha256?: string;
        message?: string;
      };
      if (data.id !== id) return;
      if (data.type === "progress" && data.bytesHashed !== undefined && data.totalBytes !== undefined) {
        options.onProgress?.(data.bytesHashed, data.totalBytes);
      } else if (data.type === "done" && data.sha256) {
        cleanup();
        resolve(data.sha256);
      } else if (data.type === "cancelled") {
        cleanup();
        reject(new DOMException("SHA-256 calculation aborted", "AbortError"));
      } else if (data.type === "error") {
        cleanup();
        reject(new Error(data.message ?? "Failed to compute SHA-256."));
      }
    };

    worker.onerror = (err) => {
      cleanup();
      reject(new Error(err.message || "SHA-256 worker failed."));
    };

    worker.postMessage({ type: "hash", id, file });
  });
}
