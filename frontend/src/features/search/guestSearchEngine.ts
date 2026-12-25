import type { GuestFile, GuestFolder, GuestSnapshot } from "@/features/guest/guestDb";
import type {
  SearchAppliedFilters,
  SearchBreadcrumb,
  SearchFileTypeCategory,
  SearchFilters,
  SearchResponse,
  SearchResultItem,
  SearchScopeFilter,
  SearchSortDirection,
  SearchSortField,
} from "./types";

const MAX_QUERY_LENGTH = 256;
const MAX_TOKENS = 16;
const MAX_TERM_LENGTH = 80;
const SUPPORTED_KEYS = new Set(["type", "is", "size", "before", "after"]);

export class GuestSearchSyntaxError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "GuestSearchSyntaxError";
  }
}

interface ParsedGuestQuery {
  terms: string[];
  phrases: string[];
  fileType: SearchFileTypeCategory;
  scope: SearchScopeFilter;
  starredOnly: boolean;
  recentOnly: boolean;
  minSizeBytes: number | null;
  maxSizeBytes: number | null;
  modifiedFrom: string | null;
  modifiedTo: string | null;
  folderId: string | null;
  includeSubfolders: boolean;
}

function extractExt(name: string): string {
  const dot = name.lastIndexOf(".");
  if (dot <= 0 || dot === name.length - 1) return "";
  return name.slice(dot + 1).toLowerCase();
}

function stripExt(name: string): string {
  const dot = name.lastIndexOf(".");
  return dot > 0 ? name.slice(0, dot) : name;
}

function categorize(contentType: string, name: string): SearchFileTypeCategory {
  const mime = (contentType || "").split(";")[0].trim().toLowerCase();
  if (mime === "application/pdf") return "PDF";
  if (mime.startsWith("image/")) return "IMAGES";
  if (mime.startsWith("video/")) return "VIDEOS";
  if (mime === "text/plain" || mime === "text/csv") return "TEXT";
  if (mime.includes("spreadsheetml") || mime === "application/vnd.ms-excel") return "SPREADSHEETS";
  if (mime.includes("presentationml") || mime === "application/vnd.ms-powerpoint") return "PRESENTATIONS";
  if (mime.includes("wordprocessingml") || mime === "application/msword") return "DOCUMENTS";
  const ext = extractExt(name);
  if (ext === "pdf") return "PDF";
  if (["png", "jpg", "jpeg", "webp"].includes(ext)) return "IMAGES";
  if (ext === "mp4") return "VIDEOS";
  if (["txt", "csv"].includes(ext)) return "TEXT";
  if (["xlsx", "xls"].includes(ext)) return "SPREADSHEETS";
  if (["pptx", "ppt"].includes(ext)) return "PRESENTATIONS";
  if (["docx", "doc"].includes(ext)) return "DOCUMENTS";
  return "OTHER";
}

function parseSizeToken(raw: string): { min: number | null; max: number | null } {
  const m = /^(>=|<=|>|<|=)?(\d+(?:\.\d+)?)(b|kb|mb|gb|kib|mib|gib)?$/i.exec(raw.trim());
  if (!m) throw new GuestSearchSyntaxError(`Invalid size filter '${raw}'.`);
  const op = m[1] || "=";
  const num = Number.parseFloat(m[2]);
  const unit = (m[3] || "b").toLowerCase();
  const mult =
    unit === "kb" ? 1_000
      : unit === "mb" ? 1_000_000
        : unit === "gb" ? 1_000_000_000
          : unit === "kib" ? 1_024
            : unit === "mib" ? 1_048_576
              : unit === "gib" ? 1_073_741_824
                : 1;
  const bytes = Math.round(num * mult);
  if (!Number.isFinite(bytes) || bytes < 0) throw new GuestSearchSyntaxError(`Invalid size '${raw}'.`);
  if (op === ">") return { min: bytes + 1, max: null };
  if (op === ">=") return { min: bytes, max: null };
  if (op === "<") return { min: null, max: Math.max(0, bytes - 1) };
  if (op === "<=") return { min: null, max: bytes };
  return { min: bytes, max: bytes };
}

function parseDateToken(raw: string, key: string): string {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(raw)) {
    throw new GuestSearchSyntaxError(`Invalid date for '${key}:' (${raw}). Use YYYY-MM-DD.`);
  }
  const d = new Date(`${raw}T00:00:00Z`);
  if (Number.isNaN(d.getTime()) || d.toISOString().slice(0, 10) !== raw) {
    throw new GuestSearchSyntaxError(`Invalid date for '${key}:' (${raw}). Use YYYY-MM-DD.`);
  }
  return raw;
}

function parseTypeToken(raw: string): SearchFileTypeCategory {
  const t = raw.toLowerCase();
  if (t === "all") return "ALL";
  if (t === "folder" || t === "folders") return "FOLDERS";
  if (["doc", "docs", "document", "documents", "docx"].includes(t)) return "DOCUMENTS";
  if (t === "pdf") return "PDF";
  if (["image", "images", "img", "png", "jpg", "jpeg", "webp"].includes(t)) return "IMAGES";
  if (["video", "videos", "mp4"].includes(t)) return "VIDEOS";
  if (["sheet", "sheets", "spreadsheet", "spreadsheets", "xlsx"].includes(t)) return "SPREADSHEETS";
  if (["slide", "slides", "presentation", "presentations", "pptx"].includes(t)) return "PRESENTATIONS";
  if (["text", "txt", "csv"].includes(t)) return "TEXT";
  if (t === "other") return "OTHER";
  throw new GuestSearchSyntaxError(`Unsupported type filter '${raw}'.`);
}

function parseGuestQuery(rawQuery: string, filters?: SearchFilters): ParsedGuestQuery {
  const normalized = (rawQuery ?? "").normalize("NFC").trim();
  if (normalized.length > MAX_QUERY_LENGTH) {
    throw new GuestSearchSyntaxError(`Search query must not exceed ${MAX_QUERY_LENGTH} characters.`);
  }

  let fileType: SearchFileTypeCategory = filters?.fileType ?? "ALL";
  let scope: SearchScopeFilter = filters?.scope ?? "ALL";
  let starredOnly = Boolean(filters?.starredOnly);
  let recentOnly = Boolean(filters?.recentOnly);
  let minSizeBytes: number | null = filters?.minSizeBytes ?? null;
  let maxSizeBytes: number | null = filters?.maxSizeBytes ?? null;
  let modifiedFrom: string | null = filters?.modifiedFrom ?? null;
  let modifiedTo: string | null = filters?.modifiedTo ?? null;
  const folderId = filters?.folderId ?? null;
  const includeSubfolders = filters?.includeSubfolders !== false;

  const terms: string[] = [];
  const phrases: string[] = [];
  let tokenCount = 0;

  let i = 0;
  while (i < normalized.length) {
    while (i < normalized.length && /\s/.test(normalized[i])) i++;
    if (i >= normalized.length) break;
    tokenCount++;
    if (tokenCount > MAX_TOKENS) {
      throw new GuestSearchSyntaxError(`Search query contains too many terms (maximum ${MAX_TOKENS}).`);
    }
    if (normalized[i] === '"') {
      const end = normalized.indexOf('"', i + 1);
      if (end < 0) throw new GuestSearchSyntaxError("Unclosed quote in search query.");
      const phrase = normalized.slice(i + 1, end).trim().toLowerCase();
      if (phrase.length > MAX_TERM_LENGTH) throw new GuestSearchSyntaxError("Search phrase is too long.");
      if (phrase) phrases.push(phrase);
      i = end + 1;
      continue;
    }
    const start = i;
    while (i < normalized.length && !/\s/.test(normalized[i])) {
      if (normalized[i] === '"') throw new GuestSearchSyntaxError("Quotes must surround complete phrases.");
      i++;
    }
    const tok = normalized.slice(start, i);
    if (tok.length > MAX_TERM_LENGTH) throw new GuestSearchSyntaxError("Search term is too long.");

    const colon = tok.indexOf(":");
    if (colon > 0 && colon < tok.length - 1) {
      const key = tok.slice(0, colon).toLowerCase();
      const val = tok.slice(colon + 1).trim();
      if (!SUPPORTED_KEYS.has(key)) {
        throw new GuestSearchSyntaxError(`Unsupported search filter '${key}:'.`);
      }
      if (key === "type") {
        const parsed = parseTypeToken(val);
        fileType = parsed;
        if (parsed === "FOLDERS") scope = "FOLDERS";
      } else if (key === "is") {
        const low = val.toLowerCase();
        if (low === "starred") starredOnly = true;
        else if (low === "recent") recentOnly = true;
        else if (low === "folder" || low === "folders") scope = "FOLDERS";
        else if (low === "file" || low === "files") scope = "FILES";
        else throw new GuestSearchSyntaxError(`Unsupported 'is:' filter '${val}'.`);
      } else if (key === "size") {
        const b = parseSizeToken(val);
        if (b.min !== null) minSizeBytes = minSizeBytes === null ? b.min : Math.max(minSizeBytes, b.min);
        if (b.max !== null) maxSizeBytes = maxSizeBytes === null ? b.max : Math.min(maxSizeBytes, b.max);
      } else if (key === "before") {
        const d = parseDateToken(val, "before");
        modifiedTo = !modifiedTo || d < modifiedTo ? d : modifiedTo;
      } else if (key === "after") {
        const d = parseDateToken(val, "after");
        modifiedFrom = !modifiedFrom || d > modifiedFrom ? d : modifiedFrom;
      }
      continue;
    }
    terms.push(tok.toLowerCase());
  }

  if (minSizeBytes !== null && maxSizeBytes !== null && minSizeBytes > maxSizeBytes) {
    throw new GuestSearchSyntaxError("Minimum file size cannot exceed maximum file size.");
  }
  if (modifiedFrom && modifiedTo && modifiedFrom > modifiedTo) {
    throw new GuestSearchSyntaxError("Start date cannot be after end date.");
  }

  return {
    terms: Array.from(new Set(terms)),
    phrases: Array.from(new Set(phrases)),
    fileType,
    scope,
    starredOnly,
    recentOnly,
    minSizeBytes,
    maxSizeBytes,
    modifiedFrom,
    modifiedTo,
    folderId,
    includeSubfolders,
  };
}

/**
 * Bounded Levenshtein distance for lightweight local typo tolerance (max length 80).
 */
function similarityScore(a: string, b: string): number {
  const s = a.slice(0, 64);
  const t = b.slice(0, 64);
  if (!s || !t) return 0;
  if (s === t) return 1;
  const maxEdits = Math.max(1, Math.min(2, Math.floor(s.length / 3)));
  // Check against full name and individual tokens for fair word-level fuzzy matching
  const words = t.split(/[\s\-_.]+/).filter(Boolean);
  let best = 0;
  for (const cand of [t, ...words]) {
    if (Math.abs(cand.length - s.length) > maxEdits) continue;
    const prev = new Array<number>(cand.length + 1);
    const curr = new Array<number>(cand.length + 1);
    for (let j = 0; j <= cand.length; j++) prev[j] = j;
    for (let i = 1; i <= s.length; i++) {
      curr[0] = i;
      let rowMin = curr[0];
      for (let j = 1; j <= cand.length; j++) {
        const cost = s[i - 1] === cand[j - 1] ? 0 : 1;
        curr[j] = Math.min(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost);
        if (curr[j] < rowMin) rowMin = curr[j];
      }
      if (rowMin > maxEdits) {
        prev[cand.length] = maxEdits + 1;
        break;
      }
      for (let j = 0; j <= cand.length; j++) prev[j] = curr[j];
    }
    const dist = prev[cand.length];
    if (dist <= maxEdits) {
      const sim = 1 - dist / Math.max(s.length, cand.length);
      if (sim > best) best = sim;
    }
  }
  return best;
}

function rankName(
  lowerName: string,
  itemType: "FILE" | "FOLDER",
  primary: string,
  starred: boolean,
  isRecent: boolean
): { score: number; kind: SearchResultItem["matchKind"] } {
  const tie = (starred ? 20 : 0) + (isRecent ? 10 : 0);
  if (!primary) return { score: tie, kind: "FILTER" };
  const stem = itemType === "FILE" ? stripExt(lowerName) : lowerName;
  if (lowerName === primary) return { score: 1000 + tie, kind: "EXACT" };
  if (stem === primary) return { score: 850 + tie, kind: "STEM" };
  if (lowerName.startsWith(primary)) return { score: 700 + tie, kind: "PREFIX" };
  const wordNorm = " " + lowerName.replace(/[-_.]+/g, " ");
  if (wordNorm.includes(" " + primary)) return { score: 550 + tie, kind: "WORD" };
  if (lowerName.includes(primary)) return { score: 400 + tie, kind: "SUBSTRING" };
  const sim = primary.length >= 3 ? similarityScore(primary, lowerName) : 0;
  return { score: 100 + Math.min(180, Math.round(sim * 180)) + tie, kind: "FUZZY" };
}

function matchesDateRange(iso: string, from: string | null, to: string | null): boolean {
  if (!from && !to) return true;
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return false;
  if (from) {
    const start = new Date(`${from}T00:00:00`);
    if (d < start) return false;
  }
  if (to) {
    const end = new Date(`${to}T23:59:59.999`);
    if (d > end) return false;
  }
  return true;
}

/**
 * Pure browser-local search over the guest IndexedDB snapshot (zero cloud API calls).
 */
export function runGuestSearch(
  snapshot: GuestSnapshot,
  params: {
    query: string;
    filters?: SearchFilters;
    sort?: SearchSortField;
    direction?: SearchSortDirection;
    page?: number;
    size?: number;
  }
): SearchResponse {
  const start = performance.now();
  const parsed = parseGuestQuery(params.query, params.filters);

  // Build active folder map and ancestor breadcrumbs strictly excluding trashed ancestors.
  const allFolders = new Map<string, GuestFolder>();
  for (const f of snapshot.folders) allFolders.set(f.folderId, f);

  const activeFolderChain = new Map<string, SearchBreadcrumb[]>();
  const isFolderChainActive = (folderId: string): SearchBreadcrumb[] | null => {
    if (activeFolderChain.has(folderId)) return activeFolderChain.get(folderId)!;
    const seen = new Set<string>();
    const chain: SearchBreadcrumb[] = [];
    let cur: string | null = folderId;
    while (cur) {
      if (seen.has(cur)) return null;
      seen.add(cur);
      const node = allFolders.get(cur);
      if (!node || node.state !== "ACTIVE") return null;
      chain.unshift({ folderId: node.folderId, displayName: node.displayName });
      cur = node.parentFolderId;
    }
    activeFolderChain.set(folderId, chain);
    return chain;
  };

  const recentMap = new Map<string, string>();
  for (const r of snapshot.recentFileIds) recentMap.set(r.fileId, r.accessedAt);

  const hasText = parsed.terms.length > 0 || parsed.phrases.length > 0;
  const primary = parsed.phrases[0] ?? parsed.terms.join(" ");

  const matchesText = (lowerName: string): boolean => {
    for (const p of parsed.phrases) {
      if (!lowerName.includes(p)) return false;
    }
    for (const t of parsed.terms) {
      if (lowerName.includes(t)) continue;
      if (t.length >= 3 && similarityScore(t, lowerName) >= 0.6) continue;
      return false;
    }
    return true;
  };

  const items: SearchResultItem[] = [];

  // Folders
  const wantFolders =
    parsed.scope !== "FILES" &&
    !parsed.recentOnly &&
    parsed.minSizeBytes === null &&
    parsed.maxSizeBytes === null &&
    (parsed.fileType === "ALL" || parsed.fileType === "FOLDERS");

  if (wantFolders) {
    for (const folder of snapshot.folders) {
      if (folder.state !== "ACTIVE") continue;
      const chain = isFolderChainActive(folder.folderId);
      if (!chain) continue;
      const starred = snapshot.starredIds.has(`FOLDER:${folder.folderId}`);
      if (parsed.starredOnly && !starred) continue;
      if (!matchesDateRange(folder.updatedAt, parsed.modifiedFrom, parsed.modifiedTo)) continue;
      if (parsed.folderId) {
        const isSelf = folder.folderId === parsed.folderId;
        const isDesc = chain.some((b) => b.folderId === parsed.folderId) && !isSelf;
        if (parsed.includeSubfolders ? !isDesc : folder.parentFolderId !== parsed.folderId) continue;
      }
      if (!matchesText(folder.normalizedName)) continue;

      const crumbs = chain.slice(0, -1);
      const ranked = rankName(folder.normalizedName, "FOLDER", primary, starred, false);
      items.push({
        id: folder.folderId,
        itemType: "FOLDER",
        displayName: folder.displayName,
        contentType: "inode/directory",
        extension: "",
        fileCategory: "FOLDERS",
        sizeBytes: null,
        updatedAt: folder.updatedAt,
        createdAt: folder.createdAt,
        parentFolderId: folder.parentFolderId,
        parentFolderName: crumbs.length > 0 ? crumbs[crumbs.length - 1].displayName : null,
        breadcrumbs: crumbs,
        starred,
        lastAccessedAt: null,
        sha256: null,
        versionId: null,
        versionNumber: null,
        lockVersion: 0,
        score: ranked.score,
        matchKind: ranked.kind,
      });
    }
  }

  // Files
  const wantFiles = parsed.scope !== "FOLDERS" && parsed.fileType !== "FOLDERS";
  if (wantFiles) {
    for (const file of snapshot.files as GuestFile[]) {
      if (file.state !== "ACTIVE") continue;
      let crumbs: SearchBreadcrumb[] = [];
      if (file.folderId) {
        const chain = isFolderChainActive(file.folderId);
        if (!chain) continue;
        crumbs = chain;
      }
      const starred = snapshot.starredIds.has(`FILE:${file.fileId}`);
      const lastAccessedAt = recentMap.get(file.fileId) ?? null;
      if (parsed.starredOnly && !starred) continue;
      if (parsed.recentOnly && !lastAccessedAt) continue;
      if (parsed.minSizeBytes !== null && file.sizeBytes < parsed.minSizeBytes) continue;
      if (parsed.maxSizeBytes !== null && file.sizeBytes > parsed.maxSizeBytes) continue;
      if (!matchesDateRange(file.updatedAt, parsed.modifiedFrom, parsed.modifiedTo)) continue;
      const cat = categorize(file.contentType, file.displayName);
      if (parsed.fileType !== "ALL" && cat !== parsed.fileType) continue;
      if (parsed.folderId) {
        if (parsed.includeSubfolders) {
          if (file.folderId !== parsed.folderId && !crumbs.some((b) => b.folderId === parsed.folderId)) {
            continue;
          }
        } else if (file.folderId !== parsed.folderId) {
          continue;
        }
      }
      if (!matchesText(file.normalizedName)) continue;

      const ranked = rankName(file.normalizedName, "FILE", primary, starred, Boolean(lastAccessedAt));
      items.push({
        id: file.fileId,
        itemType: "FILE",
        displayName: file.displayName,
        contentType: file.contentType,
        extension: extractExt(file.displayName),
        fileCategory: cat,
        sizeBytes: file.sizeBytes,
        updatedAt: file.updatedAt,
        createdAt: file.createdAt,
        parentFolderId: file.folderId,
        parentFolderName: crumbs.length > 0 ? crumbs[crumbs.length - 1].displayName : null,
        breadcrumbs: crumbs,
        starred,
        lastAccessedAt,
        sha256: null,
        versionId: null,
        versionNumber: null,
        lockVersion: 0,
        score: ranked.score,
        matchKind: ranked.kind,
      });
    }
  }

  const sort: SearchSortField = params.sort ?? (hasText ? "RELEVANCE" : "MODIFIED");
  const direction: SearchSortDirection =
    params.direction ?? (sort === "NAME" ? "ASC" : "DESC");
  const mult = direction === "ASC" ? 1 : -1;

  items.sort((a, b) => {
    if (sort === "RELEVANCE") {
      if (b.score !== a.score) return b.score - a.score;
      const ta = a.updatedAt ? Date.parse(a.updatedAt) : 0;
      const tb = b.updatedAt ? Date.parse(b.updatedAt) : 0;
      if (tb !== ta) return tb - ta;
    } else if (sort === "NAME") {
      const cmp = a.displayName.toLowerCase().localeCompare(b.displayName.toLowerCase());
      if (cmp !== 0) return cmp * mult;
    } else if (sort === "SIZE") {
      const sa = a.sizeBytes ?? -1;
      const sb = b.sizeBytes ?? -1;
      if (sa !== sb) return (sa - sb) * mult;
    } else {
      const ta = a.updatedAt ? Date.parse(a.updatedAt) : 0;
      const tb = b.updatedAt ? Date.parse(b.updatedAt) : 0;
      if (ta !== tb) return (ta - tb) * mult;
    }
    if (a.itemType !== b.itemType) return a.itemType === "FOLDER" ? -1 : 1;
    return a.id.localeCompare(b.id);
  });

  const page = Math.max(1, params.page ?? 1);
  const size = Math.min(Math.max(1, params.size ?? 24), 100);
  const totalItems = items.length;
  const totalPages = totalItems === 0 ? 0 : Math.ceil(totalItems / size);
  const slice = items.slice((page - 1) * size, page * size);

  const appliedFilters: SearchAppliedFilters = {
    fileType: parsed.fileType,
    scope: parsed.scope,
    starredOnly: parsed.starredOnly,
    recentOnly: parsed.recentOnly,
    minSizeBytes: parsed.minSizeBytes,
    maxSizeBytes: parsed.maxSizeBytes,
    modifiedFrom: parsed.modifiedFrom,
    modifiedTo: parsed.modifiedTo,
    folderId: parsed.folderId,
    includeSubfolders: parsed.includeSubfolders,
    terms: parsed.terms,
    phrases: parsed.phrases,
  };

  return {
    items: slice,
    page,
    size,
    totalItems,
    totalPages,
    sort,
    direction,
    fuzzyEnabled: true,
    pgTrgmActive: false,
    tookMs: Math.max(0, Math.round(performance.now() - start)),
    appliedFilters,
  };
}
