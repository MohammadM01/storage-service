import { ALLOWED_EXTENSIONS } from "@/lib/constants";

export const GUEST_DB_NAME = "obstrix-guest-demo-v1";
export const GUEST_DB_VERSION = 1;

/** Strict 10 MB decimal guest quota (10,000,000 bytes). */
export const GUEST_QUOTA_BYTES = 10_000_000;
export const GUEST_MAX_FILES = 200;
export const GUEST_MAX_FOLDERS = 50;
export const GUEST_MAX_DEPTH = 12;
export const GUEST_MAX_NAME_LENGTH = 255;

const ALLOWED_EXT_SET = new Set<string>(ALLOWED_EXTENSIONS);
const BROADCAST_CHANNEL_NAME = "obstrix-guest-demo";

export class GuestStorageUnavailableError extends Error {
  constructor(message = "Browser-local storage (IndexedDB) is unavailable in this browsing mode.") {
    super(message);
    this.name = "GuestStorageUnavailableError";
  }
}

export class GuestQuotaExceededError extends Error {
  public readonly requiredBytes: number;
  public readonly availableBytes: number;
  public readonly usedBytes: number;

  constructor(requiredBytes: number, usedBytes: number, availableBytes: number) {
    super(
      `Not enough demo storage. Needs ${formatGuestBytes(requiredBytes)}, but only ${formatGuestBytes(availableBytes)} of ${formatGuestBytes(GUEST_QUOTA_BYTES)} is available.`
    );
    this.name = "GuestQuotaExceededError";
    this.requiredBytes = requiredBytes;
    this.usedBytes = usedBytes;
    this.availableBytes = availableBytes;
  }
}

export interface GuestFolder {
  folderId: string;
  parentFolderId: string | null;
  displayName: string;
  normalizedName: string;
  state: "ACTIVE" | "TRASHED";
  deletedByFolderId: string | null;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
}

export interface GuestFile {
  fileId: string;
  folderId: string | null;
  displayName: string;
  normalizedName: string;
  contentType: string;
  sizeBytes: number;
  state: "ACTIVE" | "TRASHED";
  deletedByFolderId: string | null;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
}

export interface GuestQuotaMeta {
  id: "quota";
  limitBytes: number;
  usedBytes: number;
  fileCount: number;
  folderCount: number;
  updatedAt: string;
}

export interface GuestSnapshot {
  quota: GuestQuotaMeta;
  folders: GuestFolder[];
  files: GuestFile[];
  starredIds: Set<string>; // "FILE:<id>" | "FOLDER:<id>"
  pinnedFolderIds: string[];
  recentFileIds: Array<{ fileId: string; accessedAt: string }>;
}

export interface GuestImportRecord {
  key: string; // `${cloudUserId}:${guestFileId}`
  cloudUserId: string;
  guestFileId: string;
  importedAt: string;
}

const MIME_BY_EXT: Record<string, string> = {
  pdf: "application/pdf",
  txt: "text/plain",
  csv: "text/csv",
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  webp: "image/webp",
  docx: "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
  xlsx: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
  pptx: "application/vnd.openxmlformats-officedocument.presentationml.presentation",
  mp4: "video/mp4",
};

export function formatGuestBytes(bytes: number): string {
  const safe = Math.max(0, bytes);
  if (safe < 1_000) return `${safe} B`;
  if (safe < 1_000_000) return `${(safe / 1_000).toFixed(safe >= 100_000 ? 0 : 1)} KB`;
  const mb = safe / 1_000_000;
  return `${mb % 1 === 0 ? mb.toFixed(0) : mb.toFixed(2).replace(/0$/, "")} MB`;
}

export function sanitizeGuestName(raw: string): string {
  const stripped = Array.from(raw.normalize("NFC").trim())
    .filter((ch) => {
      const code = ch.charCodeAt(0);
      return code >= 0x20 && code !== 0x7f;
    })
    .join("");
  const trimmed = stripped.trim();
  if (!trimmed || trimmed === "." || trimmed === "..") {
    throw new Error("Name cannot be empty, '.', or '..'.");
  }
  if (trimmed.includes("/") || trimmed.includes("\\")) {
    throw new Error("Name cannot contain path separators.");
  }
  if (trimmed.length > GUEST_MAX_NAME_LENGTH) {
    throw new Error(`Name must not exceed ${GUEST_MAX_NAME_LENGTH} characters.`);
  }
  return trimmed;
}

export function normalizeGuestName(name: string): string {
  return name.normalize("NFC").trim().toLowerCase();
}

export function getGuestExtension(filename: string): string {
  const idx = filename.lastIndexOf(".");
  if (idx <= 0 || idx === filename.length - 1) return "";
  return filename.slice(idx + 1).toLowerCase();
}

export function resolveSafeGuestMime(filename: string): string {
  const ext = getGuestExtension(filename);
  return MIME_BY_EXT[ext] ?? "application/octet-stream";
}

export function isAllowedGuestFile(filename: string): boolean {
  const ext = getGuestExtension(filename);
  return ALLOWED_EXT_SET.has(ext);
}

let dbPromise: Promise<IDBDatabase> | null = null;
let bc: BroadcastChannel | null = null;

function getChannel(): BroadcastChannel | null {
  if (typeof BroadcastChannel === "undefined") return null;
  if (!bc) {
    try {
      bc = new BroadcastChannel(BROADCAST_CHANNEL_NAME);
    } catch {
      return null;
    }
  }
  return bc;
}

export function subscribeGuestUpdates(listener: () => void): () => void {
  const channel = getChannel();
  const onMsg = () => listener();
  channel?.addEventListener("message", onMsg);
  return () => {
    channel?.removeEventListener("message", onMsg);
  };
}

function notifyChange() {
  try {
    getChannel()?.postMessage({ type: "changed", ts: Date.now() });
  } catch {
    // Ignore broadcast failures.
  }
}

export function isIndexedDbAvailable(): boolean {
  return typeof indexedDB !== "undefined";
}

function openGuestDb(): Promise<IDBDatabase> {
  if (!isIndexedDbAvailable()) {
    return Promise.reject(new GuestStorageUnavailableError());
  }
  if (dbPromise) return dbPromise;

  dbPromise = new Promise<IDBDatabase>((resolve, reject) => {
    let req: IDBOpenDBRequest;
    try {
      req = indexedDB.open(GUEST_DB_NAME, GUEST_DB_VERSION);
    } catch {
      reject(new GuestStorageUnavailableError());
      return;
    }

    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains("meta")) {
        db.createObjectStore("meta", { keyPath: "id" });
      }
      if (!db.objectStoreNames.contains("folders")) {
        const s = db.createObjectStore("folders", { keyPath: "folderId" });
        s.createIndex("by_parent", "parentFolderId", { unique: false });
      }
      if (!db.objectStoreNames.contains("files")) {
        const s = db.createObjectStore("files", { keyPath: "fileId" });
        s.createIndex("by_folder", "folderId", { unique: false });
      }
      if (!db.objectStoreNames.contains("blobs")) {
        db.createObjectStore("blobs");
      }
      if (!db.objectStoreNames.contains("stars")) {
        db.createObjectStore("stars", { keyPath: "key" });
      }
      if (!db.objectStoreNames.contains("pinned")) {
        db.createObjectStore("pinned", { keyPath: "folderId" });
      }
      if (!db.objectStoreNames.contains("recent")) {
        db.createObjectStore("recent", { keyPath: "fileId" });
      }
      if (!db.objectStoreNames.contains("imports")) {
        db.createObjectStore("imports", { keyPath: "key" });
      }
    };

    req.onsuccess = () => {
      const db = req.result;
      db.onversionchange = () => {
        db.close();
        dbPromise = null;
      };
      resolve(db);
    };

    req.onerror = () => {
      dbPromise = null;
      reject(
        new GuestStorageUnavailableError(
          "Could not open browser-local storage. Private browsing or storage restrictions may block it."
        )
      );
    };
  });

  return dbPromise;
}

function reqPromise<T>(req: IDBRequest<T>): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error ?? new Error("IndexedDB request failed"));
  });
}

function txDone(tx: IDBTransaction): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    tx.oncomplete = () => resolve();
    tx.onabort = () => reject(tx.error ?? new Error("IndexedDB transaction aborted"));
    tx.onerror = () => reject(tx.error ?? new Error("IndexedDB transaction failed"));
  });
}

function translateIdbError(err: unknown): Error {
  if (err instanceof GuestQuotaExceededError || err instanceof GuestStorageUnavailableError) {
    return err;
  }
  if (err instanceof DOMException && err.name === "QuotaExceededError") {
    return new Error(
      "Your browser ran out of local storage space. Delete some files or create an OBSTRIX account for cloud storage."
    );
  }
  return err instanceof Error ? err : new Error("Local demo storage error.");
}

function computeDepth(folderId: string | null, folderMap: Map<string, GuestFolder>): number {
  let depth = 0;
  let curr = folderId;
  const seen = new Set<string>();
  while (curr) {
    if (seen.has(curr)) break;
    seen.add(curr);
    const f = folderMap.get(curr);
    if (!f) break;
    depth++;
    curr = f.parentFolderId;
  }
  return depth;
}

function isDescendantOrSelf(
  candidateFolderId: string,
  potentialAncestorId: string,
  folderMap: Map<string, GuestFolder>
): boolean {
  let curr: string | null = candidateFolderId;
  const seen = new Set<string>();
  while (curr) {
    if (curr === potentialAncestorId) return true;
    if (seen.has(curr)) return false;
    seen.add(curr);
    curr = folderMap.get(curr)?.parentFolderId ?? null;
  }
  return false;
}

function makeUniqueName(
  desired: string,
  takenNormalized: Set<string>,
  isFile: boolean
): string {
  const norm = normalizeGuestName(desired);
  if (!takenNormalized.has(norm)) return desired;
  const dot = isFile ? desired.lastIndexOf(".") : -1;
  const base = dot > 0 ? desired.slice(0, dot) : desired;
  const ext = dot > 0 ? desired.slice(dot) : "";
  for (let i = 2; i < 500; i++) {
    const candidate = `${base} (${i})${ext}`;
    if (!takenNormalized.has(normalizeGuestName(candidate))) return candidate;
  }
  return `${base} (${Date.now()})${ext}`;
}

export async function getGuestSnapshot(): Promise<GuestSnapshot> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["meta", "folders", "files", "stars", "pinned", "recent"], "readonly");
    const [folders, files, stars, pinned, recent] = await Promise.all([
      reqPromise<GuestFolder[]>(tx.objectStore("folders").getAll()),
      reqPromise<GuestFile[]>(tx.objectStore("files").getAll()),
      reqPromise<Array<{ key: string }>>(tx.objectStore("stars").getAll()),
      reqPromise<Array<{ folderId: string; order: number }>>(tx.objectStore("pinned").getAll()),
      reqPromise<Array<{ fileId: string; accessedAt: string }>>(tx.objectStore("recent").getAll()),
    ]);
    await txDone(tx);

    // Compute authoritative quota directly from actual stored file records so it never drifts!
    const usedBytes = files.reduce((sum, f) => sum + (f.sizeBytes || 0), 0);
    const quota: GuestQuotaMeta = {
      id: "quota",
      limitBytes: GUEST_QUOTA_BYTES,
      usedBytes,
      fileCount: files.length,
      folderCount: folders.length,
      updatedAt: new Date().toISOString(),
    };

    const pinnedFolderIds = pinned
      .sort((a, b) => a.order - b.order)
      .map((p) => p.folderId);
    const recentFileIds = recent.sort((a, b) => b.accessedAt.localeCompare(a.accessedAt));
    return {
      quota,
      folders,
      files,
      starredIds: new Set(stars.map((s) => s.key)),
      pinnedFolderIds,
      recentFileIds,
    };
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function getGuestFileSummary(): Promise<{ fileCount: number; folderCount: number; totalBytes: number }> {
  if (!isIndexedDbAvailable()) return { fileCount: 0, folderCount: 0, totalBytes: 0 };
  try {
    const snap = await getGuestSnapshot();
    const activeFiles = snap.files.filter((f) => f.state === "ACTIVE");
    const activeFolders = snap.folders.filter((f) => f.state === "ACTIVE");
    return {
      fileCount: activeFiles.length,
      folderCount: activeFolders.length,
      totalBytes: activeFiles.reduce((acc, f) => acc + f.sizeBytes, 0),
    };
  } catch {
    return { fileCount: 0, folderCount: 0, totalBytes: 0 };
  }
}

export async function getGuestBlob(fileId: string): Promise<Blob | null> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["blobs"], "readonly");
    const val = await reqPromise<Blob | undefined>(tx.objectStore("blobs").get(fileId));
    await txDone(tx);
    return val ?? null;
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestCreateFolder(
  name: string,
  parentFolderId: string | null
): Promise<GuestFolder> {
  const cleanName = sanitizeGuestName(name);
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["folders", "files", "meta"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");

    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);

    if (allFolders.length >= GUEST_MAX_FOLDERS) {
      tx.abort();
      throw new Error(`Demo workspace supports up to ${GUEST_MAX_FOLDERS} folders.`);
    }
    const folderMap = new Map(allFolders.map((f) => [f.folderId, f]));
    if (parentFolderId) {
      const parent = folderMap.get(parentFolderId);
      if (!parent || parent.state !== "ACTIVE") {
        tx.abort();
        throw new Error("Parent folder no longer exists.");
      }
      if (computeDepth(parentFolderId, folderMap) >= GUEST_MAX_DEPTH) {
        tx.abort();
        throw new Error(`Maximum folder depth (${GUEST_MAX_DEPTH}) reached.`);
      }
    }

    const taken = new Set<string>();
    for (const f of allFolders) {
      if (f.state === "ACTIVE" && f.parentFolderId === parentFolderId) taken.add(f.normalizedName);
    }
    for (const f of allFiles) {
      if (f.state === "ACTIVE" && f.folderId === parentFolderId) taken.add(f.normalizedName);
    }
    const norm = normalizeGuestName(cleanName);
    if (taken.has(norm)) {
      tx.abort();
      throw new Error(`An item named "${cleanName}" already exists in this folder.`);
    }

    const now = new Date().toISOString();
    const folder: GuestFolder = {
      folderId: crypto.randomUUID(),
      parentFolderId,
      displayName: cleanName,
      normalizedName: norm,
      state: "ACTIVE",
      deletedByFolderId: null,
      createdAt: now,
      updatedAt: now,
      deletedAt: null,
    };
    folderStore.put(folder);
    await txDone(tx);
    notifyChange();
    return folder;
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestUploadFiles(
  entries: Array<{ file: File; folderId: string | null; relativeDirPath?: string }>
): Promise<{ uploaded: GuestFile[]; rejectedUnsupported: string[] }> {
  if (entries.length === 0) return { uploaded: [], rejectedUnsupported: [] };

  const accepted: Array<{ file: File; cleanName: string; folderId: string | null; relativeDirPath?: string }> = [];
  const rejectedUnsupported: string[] = [];
  for (const e of entries) {
    const cleanName = sanitizeGuestName(e.file.name);
    if (!isAllowedGuestFile(cleanName)) {
      rejectedUnsupported.push(cleanName);
      continue;
    }
    accepted.push({ file: e.file, cleanName, folderId: e.folderId, relativeDirPath: e.relativeDirPath });
  }
  if (accepted.length === 0) {
    return { uploaded: [], rejectedUnsupported };
  }

  const incomingBytes = accepted.reduce((sum, e) => sum + e.file.size, 0);

  try {
    const db = await openGuestDb();
    // Single atomic readwrite transaction guarantees strict 10 MB quota across concurrent uploads & tabs!
    const tx = db.transaction(["meta", "folders", "files", "blobs"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const blobStore = tx.objectStore("blobs");
    const metaStore = tx.objectStore("meta");

    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);

    const currentUsed = allFiles.reduce((sum, f) => sum + (f.sizeBytes || 0), 0);
    if (currentUsed + incomingBytes > GUEST_QUOTA_BYTES) {
      const avail = Math.max(0, GUEST_QUOTA_BYTES - currentUsed);
      tx.abort();
      throw new GuestQuotaExceededError(incomingBytes, currentUsed, avail);
    }
    if (allFiles.length + accepted.length > GUEST_MAX_FILES) {
      tx.abort();
      throw new Error(`Demo workspace supports up to ${GUEST_MAX_FILES} files.`);
    }

    const folderMap = new Map(allFolders.map((f) => [f.folderId, f]));
    const activeTakenByDir = new Map<string, Set<string>>();
    const dirKey = (fid: string | null) => fid ?? "__ROOT__";
    const ensureSet = (fid: string | null) => {
      const k = dirKey(fid);
      let s = activeTakenByDir.get(k);
      if (!s) {
        s = new Set();
        activeTakenByDir.set(k, s);
      }
      return s;
    };
    for (const f of allFolders) {
      if (f.state === "ACTIVE") ensureSet(f.parentFolderId).add(f.normalizedName);
    }
    for (const f of allFiles) {
      if (f.state === "ACTIVE") ensureSet(f.folderId).add(f.normalizedName);
    }

    const now = new Date().toISOString();
    const uploaded: GuestFile[] = [];

    // Resolve or create nested relative directories atomically if provided.
    const resolveFolderPath = (baseId: string | null, relPath?: string): string | null => {
      if (!relPath) return baseId;
      const parts = relPath.split("/").map((p) => p.trim()).filter(Boolean);
      let curr = baseId;
      for (const part of parts) {
        const cleanPart = sanitizeGuestName(part);
        const norm = normalizeGuestName(cleanPart);
        const existing = allFolders.find(
          (f) => f.state === "ACTIVE" && f.parentFolderId === curr && f.normalizedName === norm
        );
        if (existing) {
          curr = existing.folderId;
          continue;
        }
        if (allFolders.length >= GUEST_MAX_FOLDERS) {
          throw new Error(`Demo workspace supports up to ${GUEST_MAX_FOLDERS} folders.`);
        }
        if (computeDepth(curr, folderMap) >= GUEST_MAX_DEPTH) {
          throw new Error(`Maximum folder depth (${GUEST_MAX_DEPTH}) reached.`);
        }
        const nf: GuestFolder = {
          folderId: crypto.randomUUID(),
          parentFolderId: curr,
          displayName: cleanPart,
          normalizedName: norm,
          state: "ACTIVE",
          deletedByFolderId: null,
          createdAt: now,
          updatedAt: now,
          deletedAt: null,
        };
        allFolders.push(nf);
        folderMap.set(nf.folderId, nf);
        ensureSet(curr).add(norm);
        folderStore.put(nf);
        curr = nf.folderId;
      }
      return curr;
    };

    for (const entry of accepted) {
      const targetDir = resolveFolderPath(entry.folderId, entry.relativeDirPath);
      const taken = ensureSet(targetDir);
      const uniqueName = makeUniqueName(entry.cleanName, taken, true);
      taken.add(normalizeGuestName(uniqueName));

      const rec: GuestFile = {
        fileId: crypto.randomUUID(),
        folderId: targetDir,
        displayName: uniqueName,
        normalizedName: normalizeGuestName(uniqueName),
        contentType: resolveSafeGuestMime(uniqueName),
        sizeBytes: entry.file.size,
        state: "ACTIVE",
        deletedByFolderId: null,
        createdAt: now,
        updatedAt: now,
        deletedAt: null,
      };
      fileStore.put(rec);
      blobStore.put(entry.file, rec.fileId);
      uploaded.push(rec);
    }

    metaStore.put({
      id: "quota",
      limitBytes: GUEST_QUOTA_BYTES,
      usedBytes: currentUsed + incomingBytes,
      fileCount: allFiles.length + uploaded.length,
      folderCount: allFolders.length,
      updatedAt: now,
    } satisfies GuestQuotaMeta);

    await txDone(tx);
    notifyChange();
    return { uploaded, rejectedUnsupported };
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestRenameItem(
  itemType: "FILE" | "FOLDER",
  id: string,
  newName: string
): Promise<void> {
  const cleanName = sanitizeGuestName(newName);
  const norm = normalizeGuestName(cleanName);
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["folders", "files"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);
    const now = new Date().toISOString();

    if (itemType === "FILE") {
      const target = allFiles.find((f) => f.fileId === id && f.state === "ACTIVE");
      if (!target) throw new Error("File not found.");
      const conflict =
        allFiles.some((f) => f.fileId !== id && f.state === "ACTIVE" && f.folderId === target.folderId && f.normalizedName === norm) ||
        allFolders.some((f) => f.state === "ACTIVE" && f.parentFolderId === target.folderId && f.normalizedName === norm);
      if (conflict) throw new Error(`"${cleanName}" already exists in this folder.`);
      target.displayName = cleanName;
      target.normalizedName = norm;
      target.contentType = resolveSafeGuestMime(cleanName);
      target.updatedAt = now;
      fileStore.put(target);
    } else {
      const target = allFolders.find((f) => f.folderId === id && f.state === "ACTIVE");
      if (!target) throw new Error("Folder not found.");
      const conflict =
        allFolders.some((f) => f.folderId !== id && f.state === "ACTIVE" && f.parentFolderId === target.parentFolderId && f.normalizedName === norm) ||
        allFiles.some((f) => f.state === "ACTIVE" && f.folderId === target.parentFolderId && f.normalizedName === norm);
      if (conflict) throw new Error(`"${cleanName}" already exists in this folder.`);
      target.displayName = cleanName;
      target.normalizedName = norm;
      target.updatedAt = now;
      folderStore.put(target);
    }
    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestMoveItems(
  items: Array<{ itemType: "FILE" | "FOLDER"; id: string }>,
  destinationFolderId: string | null
): Promise<void> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["folders", "files"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);
    const folderMap = new Map(allFolders.map((f) => [f.folderId, f]));
    if (destinationFolderId) {
      const dest = folderMap.get(destinationFolderId);
      if (!dest || dest.state !== "ACTIVE") throw new Error("Destination folder is unavailable.");
    }
    const taken = new Set<string>();
    for (const f of allFolders) {
      if (f.state === "ACTIVE" && f.parentFolderId === destinationFolderId) taken.add(f.normalizedName);
    }
    for (const f of allFiles) {
      if (f.state === "ACTIVE" && f.folderId === destinationFolderId) taken.add(f.normalizedName);
    }
    const now = new Date().toISOString();

    for (const it of items) {
      if (it.itemType === "FILE") {
        const f = allFiles.find((x) => x.fileId === it.id && x.state === "ACTIVE");
        if (!f || f.folderId === destinationFolderId) continue;
        const name = makeUniqueName(f.displayName, taken, true);
        taken.add(normalizeGuestName(name));
        f.folderId = destinationFolderId;
        f.displayName = name;
        f.normalizedName = normalizeGuestName(name);
        f.updatedAt = now;
        fileStore.put(f);
      } else {
        const d = folderMap.get(it.id);
        if (!d || d.state !== "ACTIVE" || d.parentFolderId === destinationFolderId) continue;
        if (destinationFolderId && isDescendantOrSelf(destinationFolderId, d.folderId, folderMap)) {
          throw new Error("Cannot move a folder into itself or one of its subfolders.");
        }
        const name = makeUniqueName(d.displayName, taken, false);
        taken.add(normalizeGuestName(name));
        d.parentFolderId = destinationFolderId;
        d.displayName = name;
        d.normalizedName = normalizeGuestName(name);
        d.updatedAt = now;
        folderStore.put(d);
      }
    }
    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestCopyItems(
  items: Array<{ itemType: "FILE" | "FOLDER"; id: string }>,
  destinationFolderId: string | null
): Promise<void> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["meta", "folders", "files", "blobs"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const blobStore = tx.objectStore("blobs");
    const metaStore = tx.objectStore("meta");

    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);
    const folderMap = new Map(allFolders.map((f) => [f.folderId, f]));

    // Gather all source files to copy (including descendants for folders) to check exact quota upfront!
    const filesToDuplicate: Array<{ src: GuestFile; destFolderId: string | null }> = [];
    const foldersToCopy: Array<{ src: GuestFolder; newId: string; newParentId: string | null; name: string }> = [];

    const collectFolder = (srcFolder: GuestFolder, targetParentId: string | null, preferredName: string) => {
      const newFolderId = crypto.randomUUID();
      foldersToCopy.push({ src: srcFolder, newId: newFolderId, newParentId: targetParentId, name: preferredName });
      for (const childFile of allFiles) {
        if (childFile.state === "ACTIVE" && childFile.folderId === srcFolder.folderId) {
          filesToDuplicate.push({ src: childFile, destFolderId: newFolderId });
        }
      }
      for (const childFolder of allFolders) {
        if (childFolder.state === "ACTIVE" && childFolder.parentFolderId === srcFolder.folderId) {
          collectFolder(childFolder, newFolderId, childFolder.displayName);
        }
      }
    };

    const destTaken = new Set<string>();
    for (const f of allFolders) {
      if (f.state === "ACTIVE" && f.parentFolderId === destinationFolderId) destTaken.add(f.normalizedName);
    }
    for (const f of allFiles) {
      if (f.state === "ACTIVE" && f.folderId === destinationFolderId) destTaken.add(f.normalizedName);
    }

    for (const it of items) {
      if (it.itemType === "FILE") {
        const src = allFiles.find((f) => f.fileId === it.id && f.state === "ACTIVE");
        if (src) filesToDuplicate.push({ src, destFolderId: destinationFolderId });
      } else {
        const src = folderMap.get(it.id);
        if (!src || src.state !== "ACTIVE") continue;
        if (destinationFolderId && isDescendantOrSelf(destinationFolderId, src.folderId, folderMap)) {
          throw new Error("Cannot copy a folder into itself or one of its subfolders.");
        }
        const name = makeUniqueName(src.displayName, destTaken, false);
        destTaken.add(normalizeGuestName(name));
        collectFolder(src, destinationFolderId, name);
      }
    }

    const currentUsed = allFiles.reduce((sum, f) => sum + (f.sizeBytes || 0), 0);
    const addedBytes = filesToDuplicate.reduce((sum, x) => sum + x.src.sizeBytes, 0);
    if (currentUsed + addedBytes > GUEST_QUOTA_BYTES) {
      tx.abort();
      throw new GuestQuotaExceededError(addedBytes, currentUsed, Math.max(0, GUEST_QUOTA_BYTES - currentUsed));
    }

    // Read blobs inside the same tx before writing copies.
    const blobs = await Promise.all(
      filesToDuplicate.map((x) => reqPromise<Blob | undefined>(blobStore.get(x.src.fileId)))
    );

    const now = new Date().toISOString();
    for (const fc of foldersToCopy) {
      folderStore.put({
        folderId: fc.newId,
        parentFolderId: fc.newParentId,
        displayName: fc.name,
        normalizedName: normalizeGuestName(fc.name),
        state: "ACTIVE",
        deletedByFolderId: null,
        createdAt: now,
        updatedAt: now,
        deletedAt: null,
      } satisfies GuestFolder);
    }
    for (let i = 0; i < filesToDuplicate.length; i++) {
      const { src, destFolderId } = filesToDuplicate[i];
      const blob = blobs[i];
      if (!blob) continue;
      const name =
        destFolderId === destinationFolderId
          ? makeUniqueName(src.displayName, destTaken, true)
          : src.displayName;
      if (destFolderId === destinationFolderId) {
        destTaken.add(normalizeGuestName(name));
      }
      const newId = crypto.randomUUID();
      fileStore.put({
        fileId: newId,
        folderId: destFolderId,
        displayName: name,
        normalizedName: normalizeGuestName(name),
        contentType: src.contentType,
        sizeBytes: blob.size,
        state: "ACTIVE",
        deletedByFolderId: null,
        createdAt: now,
        updatedAt: now,
        deletedAt: null,
      } satisfies GuestFile);
      blobStore.put(blob, newId);
    }

    metaStore.put({
      id: "quota",
      limitBytes: GUEST_QUOTA_BYTES,
      usedBytes: currentUsed + addedBytes,
      fileCount: allFiles.length + filesToDuplicate.length,
      folderCount: allFolders.length + foldersToCopy.length,
      updatedAt: now,
    } satisfies GuestQuotaMeta);

    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestTrashItems(
  items: Array<{ itemType: "FILE" | "FOLDER"; id: string }>
): Promise<void> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["folders", "files"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);
    const now = new Date().toISOString();

    const trashFolderRecursive = (rootId: string, byId: string) => {
      for (const f of allFiles) {
        if (f.state === "ACTIVE" && f.folderId === byId) {
          f.state = "TRASHED";
          f.deletedByFolderId = rootId;
          f.deletedAt = now;
          f.updatedAt = now;
          fileStore.put(f);
        }
      }
      for (const d of allFolders) {
        if (d.state === "ACTIVE" && d.parentFolderId === byId) {
          d.state = "TRASHED";
          d.deletedByFolderId = rootId;
          d.deletedAt = now;
          d.updatedAt = now;
          folderStore.put(d);
          trashFolderRecursive(rootId, d.folderId);
        }
      }
    };

    for (const it of items) {
      if (it.itemType === "FILE") {
        const f = allFiles.find((x) => x.fileId === it.id && x.state === "ACTIVE");
        if (f) {
          f.state = "TRASHED";
          f.deletedByFolderId = null;
          f.deletedAt = now;
          f.updatedAt = now;
          fileStore.put(f);
        }
      } else {
        const d = allFolders.find((x) => x.folderId === it.id && x.state === "ACTIVE");
        if (d) {
          d.state = "TRASHED";
          d.deletedByFolderId = null;
          d.deletedAt = now;
          d.updatedAt = now;
          folderStore.put(d);
          trashFolderRecursive(d.folderId, d.folderId);
        }
      }
    }
    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestRestoreItem(itemType: "FILE" | "FOLDER", id: string): Promise<void> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["folders", "files"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);
    const folderMap = new Map(allFolders.map((f) => [f.folderId, f]));
    const now = new Date().toISOString();

    const activeTaken = (dirId: string | null) => {
      const s = new Set<string>();
      for (const f of allFolders) {
        if (f.state === "ACTIVE" && f.parentFolderId === dirId) s.add(f.normalizedName);
      }
      for (const f of allFiles) {
        if (f.state === "ACTIVE" && f.folderId === dirId) s.add(f.normalizedName);
      }
      return s;
    };

    if (itemType === "FILE") {
      const f = allFiles.find((x) => x.fileId === id && x.state === "TRASHED");
      if (!f) return;
      const parentOk = f.folderId && folderMap.get(f.folderId)?.state === "ACTIVE";
      const targetDir = parentOk ? f.folderId : null;
      const name = makeUniqueName(f.displayName, activeTaken(targetDir), true);
      f.folderId = targetDir;
      f.displayName = name;
      f.normalizedName = normalizeGuestName(name);
      f.state = "ACTIVE";
      f.deletedByFolderId = null;
      f.deletedAt = null;
      f.updatedAt = now;
      fileStore.put(f);
    } else {
      const d = folderMap.get(id);
      if (!d || d.state !== "TRASHED") return;
      const parentOk = d.parentFolderId && folderMap.get(d.parentFolderId)?.state === "ACTIVE";
      const targetParent = parentOk ? d.parentFolderId : null;
      const name = makeUniqueName(d.displayName, activeTaken(targetParent), false);
      d.parentFolderId = targetParent;
      d.displayName = name;
      d.normalizedName = normalizeGuestName(name);
      d.state = "ACTIVE";
      d.deletedByFolderId = null;
      d.deletedAt = null;
      d.updatedAt = now;
      folderStore.put(d);
      for (const f of allFiles) {
        if (f.state === "TRASHED" && f.deletedByFolderId === id) {
          f.state = "ACTIVE";
          f.deletedByFolderId = null;
          f.deletedAt = null;
          f.updatedAt = now;
          fileStore.put(f);
        }
      }
      for (const child of allFolders) {
        if (child.state === "TRASHED" && child.deletedByFolderId === id) {
          child.state = "ACTIVE";
          child.deletedByFolderId = null;
          child.deletedAt = null;
          child.updatedAt = now;
          folderStore.put(child);
        }
      }
    }
    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestPermanentDelete(
  itemType: "FILE" | "FOLDER",
  id: string
): Promise<void> {
  try {
    const db = await openGuestDb();
    const tx = db.transaction(["meta", "folders", "files", "blobs", "stars", "pinned", "recent"], "readwrite");
    const folderStore = tx.objectStore("folders");
    const fileStore = tx.objectStore("files");
    const blobStore = tx.objectStore("blobs");
    const starStore = tx.objectStore("stars");
    const pinnedStore = tx.objectStore("pinned");
    const recentStore = tx.objectStore("recent");

    const [allFolders, allFiles] = await Promise.all([
      reqPromise<GuestFolder[]>(folderStore.getAll()),
      reqPromise<GuestFile[]>(fileStore.getAll()),
    ]);

    const removeFileIds = new Set<string>();
    const removeFolderIds = new Set<string>();

    if (itemType === "FILE") {
      removeFileIds.add(id);
    } else {
      removeFolderIds.add(id);
      const stack = [id];
      while (stack.length > 0) {
        const curr = stack.pop()!;
        for (const f of allFiles) {
          if (f.folderId === curr) removeFileIds.add(f.fileId);
        }
        for (const d of allFolders) {
          if (d.parentFolderId === curr && !removeFolderIds.has(d.folderId)) {
            removeFolderIds.add(d.folderId);
            stack.push(d.folderId);
          }
        }
      }
    }

    for (const fid of removeFileIds) {
      fileStore.delete(fid);
      blobStore.delete(fid);
      starStore.delete(`FILE:${fid}`);
      recentStore.delete(fid);
    }
    for (const did of removeFolderIds) {
      folderStore.delete(did);
      starStore.delete(`FOLDER:${did}`);
      pinnedStore.delete(did);
    }

    const remainingBytes = allFiles
      .filter((f) => !removeFileIds.has(f.fileId))
      .reduce((sum, f) => sum + f.sizeBytes, 0);
    tx.objectStore("meta").put({
      id: "quota",
      limitBytes: GUEST_QUOTA_BYTES,
      usedBytes: remainingBytes,
      fileCount: allFiles.length - removeFileIds.size,
      folderCount: allFolders.length - removeFolderIds.size,
      updatedAt: new Date().toISOString(),
    } satisfies GuestQuotaMeta);

    await txDone(tx);
    notifyChange();
  } catch (err) {
    throw translateIdbError(err);
  }
}

export async function guestToggleStar(itemType: "FILE" | "FOLDER", id: string, starred: boolean) {
  const db = await openGuestDb();
  const tx = db.transaction(["stars"], "readwrite");
  const key = `${itemType}:${id}`;
  if (starred) tx.objectStore("stars").put({ key });
  else tx.objectStore("stars").delete(key);
  await txDone(tx);
  notifyChange();
}

export async function guestTogglePin(folderId: string, pinned: boolean) {
  const db = await openGuestDb();
  const tx = db.transaction(["pinned"], "readwrite");
  const store = tx.objectStore("pinned");
  if (pinned) {
    const existing = await reqPromise<Array<{ folderId: string; order: number }>>(store.getAll());
    if (existing.length >= 10 && !existing.some((x) => x.folderId === folderId)) {
      tx.abort();
      throw new Error("You can pin up to 10 folders in the demo workspace.");
    }
    store.put({ folderId, order: existing.length });
  } else {
    store.delete(folderId);
  }
  await txDone(tx);
  notifyChange();
}

export async function guestRecordRecent(fileId: string) {
  const db = await openGuestDb();
  const tx = db.transaction(["recent"], "readwrite");
  tx.objectStore("recent").put({ fileId, accessedAt: new Date().toISOString() });
  await txDone(tx);
  notifyChange();
}

export async function guestMarkFileImported(cloudUserId: string, guestFileId: string) {
  const db = await openGuestDb();
  const tx = db.transaction(["imports"], "readwrite");
  const key = `${cloudUserId}:${guestFileId}`;
  tx.objectStore("imports").put({
    key,
    cloudUserId,
    guestFileId,
    importedAt: new Date().toISOString(),
  } satisfies GuestImportRecord);
  await txDone(tx);
}

export async function guestListImportedIds(cloudUserId: string): Promise<Set<string>> {
  const db = await openGuestDb();
  const tx = db.transaction(["imports"], "readonly");
  const rows = await reqPromise<GuestImportRecord[]>(tx.objectStore("imports").getAll());
  await txDone(tx);
  return new Set(rows.filter((r) => r.cloudUserId === cloudUserId).map((r) => r.guestFileId));
}

export async function clearGuestWorkspace(): Promise<void> {
  const db = await openGuestDb();
  const tx = db.transaction(
    ["meta", "folders", "files", "blobs", "stars", "pinned", "recent", "imports"],
    "readwrite"
  );
  for (const name of ["meta", "folders", "files", "blobs", "stars", "pinned", "recent", "imports"]) {
    tx.objectStore(name).clear();
  }
  tx.objectStore("meta").put({
    id: "quota",
    limitBytes: GUEST_QUOTA_BYTES,
    usedBytes: 0,
    fileCount: 0,
    folderCount: 0,
    updatedAt: new Date().toISOString(),
  } satisfies GuestQuotaMeta);
  await txDone(tx);
  notifyChange();
}
