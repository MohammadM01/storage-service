/// <reference lib="webworker" />
import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex } from "@noble/hashes/utils.js";

const SLICE_SIZE_BYTES = 4 * 1024 * 1024; // 4 MiB bounded-memory read slices

interface HashRequestMessage {
  type: "hash";
  id: string;
  file: Blob;
}

interface CancelMessage {
  type: "cancel";
  id: string;
}

type WorkerInMessage = HashRequestMessage | CancelMessage;

const cancelledIds = new Set<string>();

self.onmessage = async (event: MessageEvent<WorkerInMessage>) => {
  const msg = event.data;
  if (msg.type === "cancel") {
    cancelledIds.add(msg.id);
    return;
  }

  const { id, file } = msg;
  const total = file.size;
  const hasher = sha256.create();
  let offset = 0;

  try {
    while (offset < total) {
      if (cancelledIds.has(id)) {
        cancelledIds.delete(id);
        self.postMessage({ type: "cancelled", id });
        return;
      }
      const end = Math.min(offset + SLICE_SIZE_BYTES, total);
      const buffer = await file.slice(offset, end).arrayBuffer();
      hasher.update(new Uint8Array(buffer));
      offset = end;
      self.postMessage({ type: "progress", id, bytesHashed: offset, totalBytes: total });
    }
    const hex = bytesToHex(hasher.digest());
    self.postMessage({ type: "done", id, sha256: hex });
  } catch (err) {
    self.postMessage({
      type: "error",
      id,
      message: err instanceof Error ? err.message : "Failed to compute file SHA-256.",
    });
  }
};
