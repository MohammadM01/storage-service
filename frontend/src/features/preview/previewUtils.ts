import type { PreviewFormat } from "./types";

export const MAX_TEXT_PREVIEW_BYTES = 2 * 1024 * 1024; // 2 MiB
export const MAX_CSV_PREVIEW_BYTES = 2 * 1024 * 1024; // 2 MiB
export const MAX_CSV_ROWS = 1000;
export const MAX_CSV_COLS = 50;
export const MAX_OFFICE_SOURCE_BYTES = 16 * 1024 * 1024; // 16 MiB zip input
export const MAX_OFFICE_UNCOMPRESSED_BYTES = 20 * 1024 * 1024; // 20 MiB expansion limit
export const MAX_OFFICE_ENTRIES = 120;
export const MAX_XLSX_ROWS = 500;
export const MAX_XLSX_COLS = 50;
export const MAX_DOCX_BLOCKS = 800;

export function detectPreviewFormat(contentType: string | undefined, filename: string): PreviewFormat {
  const mime = (contentType ?? "").split(";")[0].trim().toLowerCase();
  if (mime === "image/png" || mime === "image/jpeg" || mime === "image/jpg" || mime === "image/webp") {
    return "image";
  }
  if (mime === "application/pdf") return "pdf";
  if (mime === "video/mp4") return "video";
  if (mime === "text/csv") return "csv";
  if (mime === "text/plain") return "text";
  if (mime === "application/vnd.openxmlformats-officedocument.wordprocessingml.document") return "docx";
  if (mime === "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet") return "xlsx";

  // Fallback by extension ONLY when MIME is generic octet-stream (never promotes HTML/SVG/JS).
  if (!mime || mime === "application/octet-stream") {
    const ext = filename.includes(".") ? filename.split(".").pop()?.toLowerCase() ?? "" : "";
    if (ext === "png" || ext === "jpg" || ext === "jpeg" || ext === "webp") return "image";
    if (ext === "pdf") return "pdf";
    if (ext === "mp4") return "video";
    if (ext === "csv") return "csv";
    if (ext === "txt") return "text";
    if (ext === "docx") return "docx";
    if (ext === "xlsx") return "xlsx";
  }
  return "unsupported";
}

export function isPreviewSupported(contentType: string | undefined, filename: string): boolean {
  return detectPreviewFormat(contentType, filename) !== "unsupported";
}

export interface ParsedCsv {
  headers: string[];
  rows: string[][];
  truncatedRows: boolean;
  truncatedCols: boolean;
  totalParsedRows: number;
}

/**
 * Safe RFC-4180 CSV parser returning inert strings (never evaluates spreadsheet formulas).
 */
export function parseBoundedCsv(raw: string): ParsedCsv {
  const rows: string[][] = [];
  let row: string[] = [];
  let field = "";
  let inQuotes = false;
  let truncatedRows = false;
  let truncatedCols = false;
  let maxCols = 0;

  const text = raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw;

  const pushRow = () => {
    if (row.length > MAX_CSV_COLS) {
      truncatedCols = true;
      row = row.slice(0, MAX_CSV_COLS);
    }
    if (row.length > maxCols) maxCols = row.length;
    rows.push(row);
    row = [];
  };

  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (inQuotes) {
      if (ch === '"') {
        if (text[i + 1] === '"') {
          field += '"';
          i++;
        } else {
          inQuotes = false;
        }
      } else {
        field += ch;
      }
      continue;
    }

    if (ch === '"') {
      inQuotes = true;
    } else if (ch === ",") {
      if (row.length < MAX_CSV_COLS) row.push(field);
      else truncatedCols = true;
      field = "";
    } else if (ch === "\r" || ch === "\n") {
      if (ch === "\r" && text[i + 1] === "\n") i++;
      if (row.length < MAX_CSV_COLS) row.push(field);
      else truncatedCols = true;
      field = "";
      pushRow();
      if (rows.length > MAX_CSV_ROWS) {
        truncatedRows = true;
        break;
      }
    } else {
      field += ch;
    }
  }

  if (!truncatedRows && (field.length > 0 || row.length > 0)) {
    if (row.length < MAX_CSV_COLS) row.push(field);
    else truncatedCols = true;
    pushRow();
  }

  if (rows.length === 0) {
    return { headers: [], rows: [], truncatedRows: false, truncatedCols: false, totalParsedRows: 0 };
  }

  const colCount = Math.min(Math.max(maxCols, rows[0].length), MAX_CSV_COLS);
  const rawHeader = rows[0];
  const headers = Array.from({ length: colCount }, (_, idx) => rawHeader[idx] ?? `Column ${idx + 1}`);
  const body = rows.slice(1, MAX_CSV_ROWS + 1).map((r) =>
    Array.from({ length: colCount }, (_, idx) => r[idx] ?? "")
  );

  return {
    headers,
    rows: body,
    truncatedRows: truncatedRows || rows.length - 1 > MAX_CSV_ROWS,
    truncatedCols,
    totalParsedRows: body.length,
  };
}

export type DocxRun = {
  text: string;
  bold?: boolean;
  italic?: boolean;
  underline?: boolean;
};

export type DocxBlock =
  | { kind: "heading"; level: 1 | 2 | 3; runs: DocxRun[] }
  | { kind: "paragraph"; runs: DocxRun[]; isListItem?: boolean }
  | { kind: "table"; rows: string[][] };

export interface ParsedDocx {
  blocks: DocxBlock[];
  truncated: boolean;
}

export interface ParsedXlsxSheet {
  name: string;
  headers: string[];
  rows: string[][];
  truncatedRows: boolean;
  truncatedCols: boolean;
}

export interface ParsedXlsx {
  sheets: ParsedXlsxSheet[];
}

function columnLettersToIndex(ref: string): number {
  const letters = ref.match(/^[A-Za-z]+/)?.[0]?.toUpperCase() ?? "";
  let idx = 0;
  for (let i = 0; i < letters.length; i++) {
    idx = idx * 26 + (letters.charCodeAt(i) - 64);
  }
  return Math.max(0, idx - 1);
}

function indexToColumnLetters(index: number): string {
  let n = index + 1;
  let s = "";
  while (n > 0) {
    const rem = (n - 1) % 26;
    s = String.fromCharCode(65 + rem) + s;
    n = Math.floor((n - 1) / 26);
  }
  return s;
}

async function openBoundedZip(blob: Blob) {
  if (blob.size > MAX_OFFICE_SOURCE_BYTES) {
    throw new Error("Document is too large for safe in-browser preview. Please download to view.");
  }
  const JSZip = (await import("jszip")).default;
  const buffer = await blob.arrayBuffer();
  const zip = await JSZip.loadAsync(buffer);
  const entryNames = Object.keys(zip.files);
  if (entryNames.length > MAX_OFFICE_ENTRIES) {
    throw new Error("Document archive exceeds safe preview entry limits.");
  }
  let expandedTotal = 0;
  const readXml = async (entryPath: string): Promise<Document | null> => {
    const normalized = entryPath.replace(/^\/+/, "");
    if (normalized.includes("..")) return null;
    const file = zip.file(normalized);
    if (!file) return null;
    const raw = await file.async("uint8array");
    expandedTotal += raw.byteLength;
    if (expandedTotal > MAX_OFFICE_UNCOMPRESSED_BYTES) {
      throw new Error("Document expands beyond safe preview memory limits.");
    }
    const text = new TextDecoder("utf-8", { fatal: false }).decode(raw);
    if (/<!DOCTYPE|<!ENTITY/i.test(text)) {
      throw new Error("Document contains disallowed XML declarations.");
    }
    const doc = new DOMParser().parseFromString(text, "application/xml");
    if (doc.querySelector("parsererror")) {
      throw new Error("Document XML structure could not be parsed safely.");
    }
    return doc;
  };
  return { zip, readXml };
}

/**
 * Safe read-only DOCX extractor returning pure React-renderable text blocks (zero innerHTML,
 * zero macros, zero external links or images).
 */
export async function parseDocxSafely(blob: Blob): Promise<ParsedDocx> {
  const { readXml } = await openBoundedZip(blob);
  const doc = await readXml("word/document.xml");
  if (!doc) {
    throw new Error("Not a valid DOCX document (missing word/document.xml).");
  }
  const body = doc.getElementsByTagNameNS("*", "body")[0];
  if (!body) {
    return { blocks: [], truncated: false };
  }

  const extractRuns = (el: Element): DocxRun[] => {
    const runs: DocxRun[] = [];
    const rNodes = el.getElementsByTagNameNS("*", "r");
    for (let i = 0; i < rNodes.length; i++) {
      const r = rNodes[i];
      const rPr = r.getElementsByTagNameNS("*", "rPr")[0];
      const bold = Boolean(rPr?.getElementsByTagNameNS("*", "b").length);
      const italic = Boolean(rPr?.getElementsByTagNameNS("*", "i").length);
      const underline = Boolean(rPr?.getElementsByTagNameNS("*", "u").length);
      const parts: string[] = [];
      for (let c = 0; c < r.childNodes.length; c++) {
        const child = r.childNodes[c];
        if (child.nodeType !== 1) continue;
        const local = (child as Element).localName;
        if (local === "t") parts.push(child.textContent ?? "");
        else if (local === "tab") parts.push("\t");
        else if (local === "br") parts.push("\n");
      }
      const txt = parts.join("");
      if (txt.length > 0) {
        runs.push({ text: txt, bold, italic, underline });
      }
    }
    return runs;
  };

  const blocks: DocxBlock[] = [];
  let truncated = false;

  for (let i = 0; i < body.childNodes.length; i++) {
    if (blocks.length >= MAX_DOCX_BLOCKS) {
      truncated = true;
      break;
    }
    const node = body.childNodes[i];
    if (node.nodeType !== 1) continue;
    const el = node as Element;

    if (el.localName === "p") {
      const pPr = el.getElementsByTagNameNS("*", "pPr")[0];
      const styleVal = pPr?.getElementsByTagNameNS("*", "pStyle")[0]?.getAttribute("w:val") ?? "";
      const isListItem = Boolean(pPr?.getElementsByTagNameNS("*", "numPr").length);
      const runs = extractRuns(el);
      if (runs.length === 0) continue;

      if (/^Heading1$/i.test(styleVal) || /^Title$/i.test(styleVal)) {
        blocks.push({ kind: "heading", level: 1, runs });
      } else if (/^Heading2$/i.test(styleVal) || /^Subtitle$/i.test(styleVal)) {
        blocks.push({ kind: "heading", level: 2, runs });
      } else if (/^Heading[3-6]$/i.test(styleVal)) {
        blocks.push({ kind: "heading", level: 3, runs });
      } else {
        blocks.push({ kind: "paragraph", runs, isListItem });
      }
    } else if (el.localName === "tbl") {
      const tableRows: string[][] = [];
      const trNodes = el.getElementsByTagNameNS("*", "tr");
      const maxRows = Math.min(trNodes.length, 200);
      for (let r = 0; r < maxRows; r++) {
        const tcNodes = trNodes[r].getElementsByTagNameNS("*", "tc");
        const cells: string[] = [];
        for (let c = 0; c < Math.min(tcNodes.length, 30); c++) {
          const textParts: string[] = [];
          const tNodes = tcNodes[c].getElementsByTagNameNS("*", "t");
          for (let k = 0; k < tNodes.length; k++) {
            textParts.push(tNodes[k].textContent ?? "");
          }
          cells.push(textParts.join(""));
        }
        tableRows.push(cells);
      }
      if (trNodes.length > maxRows) truncated = true;
      if (tableRows.length > 0) {
        blocks.push({ kind: "table", rows: tableRows });
      }
    }
  }

  return { blocks, truncated };
}

/**
 * Safe read-only XLSX extractor returning inert cell strings (formulas are NEVER evaluated,
 * scripts/macros/external links are ignored, bounded rows/cols/expansion).
 */
export async function parseXlsxSafely(blob: Blob): Promise<ParsedXlsx> {
  const { zip, readXml } = await openBoundedZip(blob);
  const workbookDoc = await readXml("xl/workbook.xml");
  if (!workbookDoc) {
    throw new Error("Not a valid XLSX workbook (missing xl/workbook.xml).");
  }

  const sharedStrings: string[] = [];
  const ssDoc = await readXml("xl/sharedStrings.xml");
  if (ssDoc) {
    const siNodes = ssDoc.getElementsByTagNameNS("*", "si");
    for (let i = 0; i < siNodes.length && i < 200_000; i++) {
      const tNodes = siNodes[i].getElementsByTagNameNS("*", "t");
      const parts: string[] = [];
      for (let k = 0; k < tNodes.length; k++) {
        parts.push(tNodes[k].textContent ?? "");
      }
      sharedStrings.push(parts.join(""));
    }
  }

  const relMap = new Map<string, string>();
  const relsDoc = await readXml("xl/_rels/workbook.xml.rels");
  if (relsDoc) {
    const rels = relsDoc.getElementsByTagNameNS("*", "Relationship");
    for (let i = 0; i < rels.length; i++) {
      const id = rels[i].getAttribute("Id") ?? "";
      const target = rels[i].getAttribute("Target") ?? "";
      if (id && target) {
        const cleaned = target.replace(/^\/+/, "");
        relMap.set(id, cleaned.startsWith("xl/") ? cleaned : `xl/${cleaned}`);
      }
    }
  }

  const sheetNodes = workbookDoc.getElementsByTagNameNS("*", "sheet");
  const sheets: ParsedXlsxSheet[] = [];
  const maxSheets = Math.min(sheetNodes.length, 15);

  for (let s = 0; s < maxSheets; s++) {
    const sh = sheetNodes[s];
    const name = sh.getAttribute("name") || `Sheet ${s + 1}`;
    const rId = sh.getAttribute("r:id") || sh.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id") || "";
    let sheetPath = relMap.get(rId) ?? `xl/worksheets/sheet${s + 1}.xml`;
    if (!zip.file(sheetPath)) {
      const fallbackPath = `xl/worksheets/sheet${s + 1}.xml`;
      if (zip.file(fallbackPath)) sheetPath = fallbackPath;
      else continue;
    }

    const sheetDoc = await readXml(sheetPath);
    if (!sheetDoc) continue;

    const rowNodes = sheetDoc.getElementsByTagNameNS("*", "row");
    const grid: string[][] = [];
    let truncatedRows = rowNodes.length > MAX_XLSX_ROWS;
    let truncatedCols = false;
    let maxColIdx = 0;

    const limitRows = Math.min(rowNodes.length, MAX_XLSX_ROWS);
    for (let r = 0; r < limitRows; r++) {
      const cells: string[] = [];
      const cNodes = rowNodes[r].getElementsByTagNameNS("*", "c");
      for (let c = 0; c < cNodes.length; c++) {
        const cell = cNodes[c];
        const ref = cell.getAttribute("r") ?? "";
        const colIdx = ref ? columnLettersToIndex(ref) : c;
        if (colIdx >= MAX_XLSX_COLS) {
          truncatedCols = true;
          continue;
        }
        if (colIdx > maxColIdx) maxColIdx = colIdx;
        const type = cell.getAttribute("t") ?? "";
        let value: string;
        if (type === "s") {
          const v = cell.getElementsByTagNameNS("*", "v")[0]?.textContent ?? "";
          const idx = Number.parseInt(v, 10);
          value = Number.isFinite(idx) && sharedStrings[idx] !== undefined ? sharedStrings[idx] : "";
        } else if (type === "inlineStr") {
          const tNodes = cell.getElementsByTagNameNS("*", "t");
          const parts: string[] = [];
          for (let k = 0; k < tNodes.length; k++) parts.push(tNodes[k].textContent ?? "");
          value = parts.join("");
        } else if (type === "b") {
          const v = cell.getElementsByTagNameNS("*", "v")[0]?.textContent ?? "";
          value = v === "1" ? "TRUE" : "FALSE";
        } else {
          // Never evaluate formulas; only display cached plain text/number value if present.
          value = cell.getElementsByTagNameNS("*", "v")[0]?.textContent ?? "";
        }
        while (cells.length < colIdx) cells.push("");
        cells[colIdx] = value;
      }
      grid.push(cells);
    }

    if (grid.length > MAX_XLSX_ROWS) truncatedRows = true;
    const colCount = Math.min(maxColIdx + 1, MAX_XLSX_COLS);
    const headers = Array.from({ length: colCount }, (_, idx) => indexToColumnLetters(idx));
    const rows = grid.map((r) => Array.from({ length: colCount }, (_, idx) => r[idx] ?? ""));
    sheets.push({ name, headers, rows, truncatedRows, truncatedCols });
  }

  return { sheets };
}
