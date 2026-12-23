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
