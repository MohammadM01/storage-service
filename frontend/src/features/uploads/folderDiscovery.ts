import { validateUploadFile } from "./validation";

export const MAX_DISCOVERY_FILES = 5_000;
export const MAX_DISCOVERY_FOLDERS = 2_000;
export const MAX_FOLDER_DEPTH = 50;

export interface DiscoveredFileEntry {
  file: File;
  /** Parent folder relative path using forward slashes ("" means directly in destination). */
  folderRelativePath: string;
  /** Full relative path including filename. */
  fullRelativePath: string;
  /** Normalized case-insensitive NFC path for duplicate detection. */
  normalizedFullPath: string;
  supported: boolean;
  rejectionReason?: string;
}

export interface DiscoveryProgress {
  scannedFiles: number;
  scannedFolders: number;
  totalBytes: number;
  currentPath: string;
}

export interface BrowserDirectoryCapabilities {
  supportsFileSystemAccess: boolean;
  supportsWebkitEntry: boolean;
  supportsWebkitDirectory: boolean;
  supportsEmptyDirectories: boolean;
}

export interface DirectoryDiscoveryResult {
  rootFolderNames: string[];
  /** Unique relative folder paths (sorted parent-first, forward-slash separated). */
  folderPaths: string[];
  /** Relative folder paths that contain zero direct files and zero subfolders. */
  emptyFolderPaths: string[];
  files: DiscoveredFileEntry[];
  supportedFiles: DiscoveredFileEntry[];
  unsupportedFiles: DiscoveredFileEntry[];
  duplicatePaths: string[];
  invalidPaths: string[];
  totalBytes: number;
  supportedBytes: number;
  truncatedByLimit: boolean;
  truncationReason?: string;
  sourceKind: "fs-access" | "webkit-entry" | "webkitdirectory" | "file-list";
  capabilities: BrowserDirectoryCapabilities;
}

export function detectDirectoryCapabilities(): BrowserDirectoryCapabilities {
  const input = typeof document !== "undefined" ? document.createElement("input") : null;
  const supportsWebkitDirectory = Boolean(input && "webkitdirectory" in input);
  const supportsFileSystemAccess =
    typeof DataTransferItem !== "undefined" &&
    typeof (DataTransferItem.prototype as unknown as Record<string, unknown>).getAsFileSystemHandle === "function";
  const supportsWebkitEntry =
    typeof DataTransferItem !== "undefined" &&
    typeof (DataTransferItem.prototype as unknown as Record<string, unknown>).webkitGetAsEntry === "function";
  return {
    supportsFileSystemAccess,
    supportsWebkitEntry,
    supportsWebkitDirectory,
    supportsEmptyDirectories: supportsFileSystemAccess || supportsWebkitEntry,
  };
}

function normalizeSegment(seg: string): { valid: boolean; display: string; norm: string; reason?: string } {
  const nfc = seg.normalize("NFC");
  if (nfc.includes("/") || nfc.includes("\\")) {
    return { valid: false, display: nfc, norm: nfc.toLowerCase(), reason: "Contains invalid path separator." };
  }
  for (let i = 0; i < nfc.length; i++) {
    const code = nfc.charCodeAt(i);
    if (code < 0x20 || code === 0x7f) {
      return { valid: false, display: nfc, norm: nfc.toLowerCase(), reason: "Contains control characters." };
    }
  }
  const trimmed = nfc.trim();
  if (!trimmed || trimmed === "." || trimmed === "..") {
    return { valid: false, display: trimmed, norm: trimmed.toLowerCase(), reason: "Invalid traversal or empty segment." };
  }
  if (trimmed.length > 255) {
    return { valid: false, display: trimmed, norm: trimmed.toLowerCase(), reason: "Name exceeds 255 characters." };
  }
  return { valid: true, display: trimmed, norm: trimmed.toLowerCase() };
}

function validateRelativeFolderPath(path: string): { valid: boolean; cleanPath: string; depth: number; reason?: string } {
  if (!path) return { valid: true, cleanPath: "", depth: 0 };
  if (path.startsWith("/") || path.startsWith("\\") || /^[A-Za-z]:/.test(path)) {
    return { valid: false, cleanPath: path, depth: 0, reason: "Absolute or drive-letter path is not allowed." };
  }
  const segments = path.split("/");
  if (segments.length > MAX_FOLDER_DEPTH) {
    return {
      valid: false,
      cleanPath: path,
      depth: segments.length,
      reason: `Exceeds maximum folder depth (${MAX_FOLDER_DEPTH} levels).`,
    };
  }
  const clean: string[] = [];
  for (const s of segments) {
    const res = normalizeSegment(s);
    if (!res.valid) {
      return { valid: false, cleanPath: path, depth: segments.length, reason: res.reason };
    }
    clean.push(res.display);
  }
  return { valid: true, cleanPath: clean.join("/"), depth: clean.length };
}

function yieldIfNeeded(counter: number): Promise<void> {
  if (counter % 50 === 0) {
    return new Promise((resolve) => window.setTimeout(resolve, 0));
  }
  return Promise.resolve();
}

function assertNotAborted(signal?: AbortSignal) {
  if (signal?.aborted) {
    throw new DOMException("Directory scan cancelled.", "AbortError");
  }
}

interface RawDiscovered {
  folderPaths: string[];
  files: { file: File; folderPath: string }[];
  truncated: boolean;
  truncationReason?: string;
}

function finalizeDiscovery(
  raw: RawDiscovered,
  sourceKind: DirectoryDiscoveryResult["sourceKind"]
): DirectoryDiscoveryResult {
  const capabilities = detectDirectoryCapabilities();
  const validFolderSet = new Map<string, string>(); // norm -> display
  const invalidPaths: string[] = [];
  const rootSet = new Set<string>();

  for (const fp of raw.folderPaths) {
    const check = validateRelativeFolderPath(fp);
    if (!check.valid) {
      invalidPaths.push(fp);
      continue;
    }
    if (!check.cleanPath) continue;
    const parts = check.cleanPath.split("/");
    rootSet.add(parts[0]);
    for (let i = 1; i <= parts.length; i++) {
      const sub = parts.slice(0, i).join("/");
      const norm = sub.normalize("NFC").toLowerCase();
      if (!validFolderSet.has(norm)) {
        validFolderSet.set(norm, sub);
      }
    }
  }

  const orderedFolders = Array.from(validFolderSet.values()).sort((a, b) => {
    const da = a.split("/").length;
    const db = b.split("/").length;
    return da !== db ? da - db : a.localeCompare(b);
  });

  const seenFileNorms = new Set<string>();
  const duplicatePaths: string[] = [];
  const files: DiscoveredFileEntry[] = [];
  const supportedFiles: DiscoveredFileEntry[] = [];
  const unsupportedFiles: DiscoveredFileEntry[] = [];
  const foldersWithContent = new Set<string>();

  let totalBytes = 0;
  let supportedBytes = 0;

  for (const entry of raw.files) {
    const fpCheck = validateRelativeFolderPath(entry.folderPath);
    const full = fpCheck.cleanPath ? `${fpCheck.cleanPath}/${entry.file.name}` : entry.file.name;
    const normFull = full.normalize("NFC").toLowerCase();

    if (!fpCheck.valid) {
      invalidPaths.push(full);
      const item: DiscoveredFileEntry = {
        file: entry.file,
        folderRelativePath: entry.folderPath,
        fullRelativePath: full,
        normalizedFullPath: normFull,
        supported: false,
        rejectionReason: fpCheck.reason ?? "Invalid relative path.",
      };
      files.push(item);
      unsupportedFiles.push(item);
      totalBytes += Math.max(0, entry.file.size);
      continue;
    }

    if (fpCheck.cleanPath) {
      const parts = fpCheck.cleanPath.split("/");
      rootSet.add(parts[0]);
      for (let i = 1; i <= parts.length; i++) {
        const sub = parts.slice(0, i).join("/");
        const norm = sub.normalize("NFC").toLowerCase();
        if (!validFolderSet.has(norm)) {
          validFolderSet.set(norm, sub);
          orderedFolders.push(sub);
        }
        foldersWithContent.add(norm);
      }
    }

    if (seenFileNorms.has(normFull)) {
      duplicatePaths.push(full);
      const item: DiscoveredFileEntry = {
        file: entry.file,
        folderRelativePath: fpCheck.cleanPath,
        fullRelativePath: full,
        normalizedFullPath: normFull,
        supported: false,
        rejectionReason: "Duplicate relative path.",
      };
      files.push(item);
      unsupportedFiles.push(item);
      totalBytes += Math.max(0, entry.file.size);
      continue;
    }
    seenFileNorms.add(normFull);

    const validationErr = validateUploadFile(entry.file);
    totalBytes += Math.max(0, entry.file.size);
    const item: DiscoveredFileEntry = {
      file: entry.file,
      folderRelativePath: fpCheck.cleanPath,
      fullRelativePath: full,
      normalizedFullPath: normFull,
      supported: !validationErr,
      rejectionReason: validationErr ?? undefined,
    };
    files.push(item);
    if (item.supported) {
      supportedFiles.push(item);
      supportedBytes += Math.max(0, entry.file.size);
    } else {
      unsupportedFiles.push(item);
    }
  }

  orderedFolders.sort((a, b) => {
    const da = a.split("/").length;
    const db = b.split("/").length;
    return da !== db ? da - db : a.localeCompare(b);
  });

  const emptyFolderPaths = orderedFolders.filter(
    (fp) => !foldersWithContent.has(fp.normalize("NFC").toLowerCase())
  );

  return {
    rootFolderNames: Array.from(rootSet).sort((a, b) => a.localeCompare(b)),
    folderPaths: orderedFolders,
    emptyFolderPaths,
    files,
    supportedFiles,
    unsupportedFiles,
    duplicatePaths,
    invalidPaths,
    totalBytes,
    supportedBytes,
    truncatedByLimit: raw.truncated,
    truncationReason: raw.truncationReason,
    sourceKind,
    capabilities,
  };
}

/**
 * Enumerates files selected via `<input webkitdirectory multiple />` or standard `<input multiple />`.
 */
export async function discoverFromFileList(
  fileList: File[] | FileList,
  onProgress?: (p: DiscoveryProgress) => void,
  signal?: AbortSignal
): Promise<DirectoryDiscoveryResult> {
  const arr = Array.from(fileList);
  const raw: RawDiscovered = { folderPaths: [], files: [], truncated: false };
  let totalBytes = 0;
  let hasRelativePaths = false;
  const folderSet = new Set<string>();

  for (let i = 0; i < arr.length; i++) {
    assertNotAborted(signal);
    if (raw.files.length >= MAX_DISCOVERY_FILES) {
      raw.truncated = true;
      raw.truncationReason = `Reached maximum scan limit of ${MAX_DISCOVERY_FILES.toLocaleString()} files.`;
      break;
    }
    const f = arr[i];
    const rel = (f as File & { webkitRelativePath?: string }).webkitRelativePath ?? "";
    let folderPath = "";
    if (rel && rel.includes("/")) {
      hasRelativePaths = true;
      const lastSlash = rel.lastIndexOf("/");
      folderPath = rel.slice(0, lastSlash);
      if (folderPath && !folderSet.has(folderPath)) {
        if (folderSet.size < MAX_DISCOVERY_FOLDERS) {
          folderSet.add(folderPath);
          raw.folderPaths.push(folderPath);
        }
      }
    }
    raw.files.push({ file: f, folderPath });
    totalBytes += Math.max(0, f.size);
    if (onProgress && (i % 25 === 0 || i === arr.length - 1)) {
      onProgress({
        scannedFiles: raw.files.length,
        scannedFolders: folderSet.size,
        totalBytes,
        currentPath: rel || f.name,
      });
    }
    await yieldIfNeeded(i);
  }

  return finalizeDiscovery(raw, hasRelativePaths ? "webkitdirectory" : "file-list");
}

interface WebkitEntryLike {
  isFile: boolean;
  isDirectory: boolean;
  name: string;
  file?: (ok: (f: File) => void, err: (e: unknown) => void) => void;
  createReader?: () => {
    readEntries: (ok: (entries: WebkitEntryLike[]) => void, err: (e: unknown) => void) => void;
  };
}

async function readAllWebkitDirectoryEntries(entry: WebkitEntryLike): Promise<WebkitEntryLike[]> {
  if (!entry.createReader) return [];
  const reader = entry.createReader();
  const collected: WebkitEntryLike[] = [];
  // Crucial: Chrome/Firefox return at most ~100 entries per readEntries() call! Loop until empty.
  while (true) {
    const batch = await new Promise<WebkitEntryLike[]>((resolve, reject) => {
      reader.readEntries(resolve, reject);
    });
    if (!batch || batch.length === 0) break;
    collected.push(...batch);
  }
  return collected;
}

async function traverseWebkitEntry(
  entry: WebkitEntryLike,
  parentPath: string,
  raw: RawDiscovered,
  state: { bytes: number; ops: number },
  onProgress?: (p: DiscoveryProgress) => void,
  signal?: AbortSignal
): Promise<void> {
  assertNotAborted(signal);
  state.ops++;
  await yieldIfNeeded(state.ops);

  if (entry.isFile && entry.file) {
    if (raw.files.length >= MAX_DISCOVERY_FILES) {
      raw.truncated = true;
      raw.truncationReason = `Reached maximum scan limit of ${MAX_DISCOVERY_FILES.toLocaleString()} files.`;
      return;
    }
    try {
      const f = await new Promise<File>((resolve, reject) => {
        entry.file!(resolve, reject);
      });
      raw.files.push({ file: f, folderPath: parentPath });
      state.bytes += Math.max(0, f.size);
      if (onProgress && raw.files.length % 20 === 0) {
        onProgress({
          scannedFiles: raw.files.length,
          scannedFolders: raw.folderPaths.length,
          totalBytes: state.bytes,
          currentPath: parentPath ? `${parentPath}/${f.name}` : f.name,
        });
      }
    } catch {
      // Unreadable entry skipped gracefully.
    }
    return;
  }

  if (entry.isDirectory) {
    if (raw.folderPaths.length >= MAX_DISCOVERY_FOLDERS) {
      raw.truncated = true;
      raw.truncationReason = `Reached maximum scan limit of ${MAX_DISCOVERY_FOLDERS.toLocaleString()} folders.`;
      return;
    }
    const dirPath = parentPath ? `${parentPath}/${entry.name}` : entry.name;
    const depth = dirPath.split("/").length;
    raw.folderPaths.push(dirPath);
    if (depth > MAX_FOLDER_DEPTH) {
      return;
    }
    if (onProgress) {
      onProgress({
        scannedFiles: raw.files.length,
        scannedFolders: raw.folderPaths.length,
        totalBytes: state.bytes,
        currentPath: dirPath,
      });
    }
    const children = await readAllWebkitDirectoryEntries(entry);
    for (const child of children) {
      assertNotAborted(signal);
      if (raw.truncated) return;
      await traverseWebkitEntry(child, dirPath, raw, state, onProgress, signal);
    }
  }
}

interface FsHandleLike {
  kind: "file" | "directory";
  name: string;
  getFile?: () => Promise<File>;
  values?: () => AsyncIterable<FsHandleLike>;
}

async function traverseFsHandle(
  handle: FsHandleLike,
  parentPath: string,
  raw: RawDiscovered,
  state: { bytes: number; ops: number },
  onProgress?: (p: DiscoveryProgress) => void,
  signal?: AbortSignal
): Promise<void> {
  assertNotAborted(signal);
  state.ops++;
  await yieldIfNeeded(state.ops);

  if (handle.kind === "file" && handle.getFile) {
    if (raw.files.length >= MAX_DISCOVERY_FILES) {
      raw.truncated = true;
      raw.truncationReason = `Reached maximum scan limit of ${MAX_DISCOVERY_FILES.toLocaleString()} files.`;
      return;
    }
    const f = await handle.getFile();
    raw.files.push({ file: f, folderPath: parentPath });
    state.bytes += Math.max(0, f.size);
    if (onProgress && raw.files.length % 20 === 0) {
      onProgress({
        scannedFiles: raw.files.length,
        scannedFolders: raw.folderPaths.length,
        totalBytes: state.bytes,
        currentPath: parentPath ? `${parentPath}/${f.name}` : f.name,
      });
    }
    return;
  }

  if (handle.kind === "directory" && handle.values) {
    if (raw.folderPaths.length >= MAX_DISCOVERY_FOLDERS) {
      raw.truncated = true;
      raw.truncationReason = `Reached maximum scan limit of ${MAX_DISCOVERY_FOLDERS.toLocaleString()} folders.`;
      return;
    }
    const dirPath = parentPath ? `${parentPath}/${handle.name}` : handle.name;
    raw.folderPaths.push(dirPath);
    if (dirPath.split("/").length > MAX_FOLDER_DEPTH) {
      return;
    }
    if (onProgress) {
      onProgress({
        scannedFiles: raw.files.length,
        scannedFolders: raw.folderPaths.length,
        totalBytes: state.bytes,
        currentPath: dirPath,
      });
    }
    for await (const child of handle.values()) {
      assertNotAborted(signal);
      if (raw.truncated) return;
      await traverseFsHandle(child, dirPath, raw, state, onProgress, signal);
    }
  }
}

/**
 * Discovers files & recursive directory trees from a browser {@link DataTransfer} drop event.
 * Feature-detects File System Access API -> webkitGetAsEntry() -> plain file list fallback.
 * Never silently flattens directories.
 */
export async function discoverFromDataTransfer(
  dataTransfer: DataTransfer,
  onProgress?: (p: DiscoveryProgress) => void,
  signal?: AbortSignal
): Promise<DirectoryDiscoveryResult> {
  const items = Array.from(dataTransfer.items ?? []);
  const raw: RawDiscovered = { folderPaths: [], files: [], truncated: false };
  const state = { bytes: 0, ops: 0 };

  if (items.length === 0) {
    return discoverFromFileList(dataTransfer.files, onProgress, signal);
  }

  // IMPORTANT: Snapshot handles/entries synchronously before the first await because
  // DataTransferItemList clears after the drop event handler returns!
  type Snapshot =
    | { kind: "handle"; handle: FsHandleLike }
    | { kind: "entry"; entry: WebkitEntryLike }
    | { kind: "file"; file: File };

  const handlePromises: Promise<Snapshot | null>[] = [];
  const syncEntries: Snapshot[] = [];
  let usedFsAccess = false;
  let usedWebkitEntry = false;

  for (const item of items) {
    if (item.kind !== "file") continue;
    const anyItem = item as DataTransferItem & {
      getAsFileSystemHandle?: () => Promise<FsHandleLike | null>;
      webkitGetAsEntry?: () => WebkitEntryLike | null;
    };
    if (typeof anyItem.getAsFileSystemHandle === "function") {
      usedFsAccess = true;
      handlePromises.push(
        anyItem.getAsFileSystemHandle()
          .then((h) => (h ? { kind: "handle" as const, handle: h } : null))
          .catch(() => null)
      );
    } else if (typeof anyItem.webkitGetAsEntry === "function") {
      const entry = anyItem.webkitGetAsEntry();
      if (entry) {
        usedWebkitEntry = true;
        syncEntries.push({ kind: "entry", entry });
      }
    } else {
      const f = item.getAsFile();
      if (f) syncEntries.push({ kind: "file", file: f });
    }
  }

  if (usedFsAccess && handlePromises.length > 0) {
    const resolved = await Promise.all(handlePromises);
    for (const snap of resolved) {
      if (!snap || snap.kind !== "handle") continue;
      assertNotAborted(signal);
      if (raw.truncated) break;
      await traverseFsHandle(snap.handle, "", raw, state, onProgress, signal);
    }
    if (raw.files.length > 0 || raw.folderPaths.length > 0) {
      return finalizeDiscovery(raw, "fs-access");
    }
  }

  if (usedWebkitEntry && syncEntries.length > 0) {
    for (const snap of syncEntries) {
      if (snap.kind !== "entry") continue;
      assertNotAborted(signal);
      if (raw.truncated) break;
      await traverseWebkitEntry(snap.entry, "", raw, state, onProgress, signal);
    }
    return finalizeDiscovery(raw, "webkit-entry");
  }

  return discoverFromFileList(dataTransfer.files, onProgress, signal);
}

