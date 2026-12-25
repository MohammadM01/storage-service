import type { ReactNode } from "react";
import { createElement } from "react";

/**
 * Extracts plain-text search terms (ignoring filter operators like type:pdf) for safe JSX highlighting.
 */
export function extractHighlightTerms(rawQuery: string): string[] {
  const out: string[] = [];
  const trimmed = rawQuery.trim();
  if (!trimmed) return out;

  let i = 0;
  while (i < trimmed.length) {
    while (i < trimmed.length && /\s/.test(trimmed[i])) i++;
    if (i >= trimmed.length) break;
    if (trimmed[i] === '"') {
      const end = trimmed.indexOf('"', i + 1);
      if (end > i + 1) {
        out.push(trimmed.slice(i + 1, end).trim());
        i = end + 1;
      } else {
        break;
      }
    } else {
      const start = i;
      while (i < trimmed.length && !/\s/.test(trimmed[i])) i++;
      const tok = trimmed.slice(start, i);
      if (!/^(type|is|size|before|after):/i.test(tok) && tok.length > 0) {
        out.push(tok);
      }
    }
  }
  return Array.from(new Set(out.map((t) => t.toLowerCase()).filter(Boolean)));
}

/**
 * Safely highlights matched substrings using pure React elements (zero dangerouslySetInnerHTML).
 */
export function highlightSearchMatch(text: string, terms: string[]): ReactNode {
  if (!text || terms.length === 0) return text;
  const lower = text.toLowerCase();
  const ranges: Array<[number, number]> = [];

  for (const rawTerm of terms) {
    const term = rawTerm.toLowerCase();
    if (!term) continue;
    let idx = 0;
    while (idx < lower.length) {
      const hit = lower.indexOf(term, idx);
      if (hit < 0) break;
      ranges.push([hit, hit + term.length]);
      idx = hit + term.length;
    }
  }
  if (ranges.length === 0) return text;

  ranges.sort((a, b) => a[0] - b[0] || b[1] - a[1]);
  const merged: Array<[number, number]> = [];
  for (const [s, e] of ranges) {
    if (!merged.length || s > merged[merged.length - 1][1]) {
      merged.push([s, e]);
    } else {
      merged[merged.length - 1][1] = Math.max(merged[merged.length - 1][1], e);
    }
  }

  const parts: ReactNode[] = [];
  let cursor = 0;
  for (let i = 0; i < merged.length; i++) {
    const [s, e] = merged[i];
    if (s > cursor) parts.push(text.slice(cursor, s));
    parts.push(
      createElement(
        "mark",
        {
          key: `m-${i}-${s}`,
          className:
            "rounded-[3px] bg-primary/20 px-0.5 font-semibold text-foreground dark:bg-zinc-200/20 dark:text-white",
        },
        text.slice(s, e)
      )
    );
    cursor = e;
  }
  if (cursor < text.length) parts.push(text.slice(cursor));
  return parts;
}

export function formatBreadcrumbPath(crumbs: Array<{ displayName: string }>): string {
  if (!crumbs || crumbs.length === 0) return "My Files";
  return `My Files / ${crumbs.map((c) => c.displayName).join(" / ")}`;
}

export const SEARCH_SYNTAX_EXAMPLES: Array<{ token: string; desc: string }> = [
  { token: "type:pdf", desc: "PDF documents" },
  { token: "type:image", desc: "Images" },
  { token: "type:video", desc: "Videos" },
  { token: "type:folder", desc: "Folders only" },
  { token: "is:starred", desc: "Starred items" },
  { token: "is:recent", desc: "Recently accessed" },
  { token: "size:>10MB", desc: "Larger than 10 MB" },
  { token: "after:2026-01-01", desc: "Modified after date" },
  { token: '"project report"', desc: "Exact phrase" },
];
