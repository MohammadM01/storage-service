import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  AlertCircle,
  Clock,
  CornerDownLeft,
  EyeOff,
  FileText,
  Film,
  Folder,
  Image as ImageIcon,
  Loader2,
  Search,
  SlidersHorizontal,
  Star,
  Table2,
  Trash2,
  X,
} from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { FileTypeIcon } from "@/features/files/FileTypeIcon";
import { toApiClientError } from "@/lib/errors";
import { formatBytes } from "@/lib/format";
import { cn } from "@/lib/utils";
import { suggestWorkspace } from "./searchApi";
import {
  clearSearchHistory,
  getSearchHistory,
  isSearchHistoryDisabled,
  recordSearchQuery,
  removeSearchHistoryItem,
  setSearchHistoryDisabled,
  subscribeSearchHistory,
} from "./searchHistory";
import {
  extractHighlightTerms,
  formatBreadcrumbPath,
  highlightSearchMatch,
  SEARCH_SYNTAX_EXAMPLES,
} from "./searchSyntax";
import type { SearchFilters, SearchResultItem } from "./types";

interface SearchCommandPaletteProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  accountKey: string;
  mode: "cloud" | "guest";
  currentFolderId?: string | null;
  /** Optional local suggestion provider (used by /demo guest workspace — zero API calls). */
  guestSuggest?: (query: string) => Promise<SearchResultItem[]>;
  /** Quick picks shown when query is empty (recent files / starred items). */
  quickSuggestions?: SearchResultItem[];
  onSelectResult: (item: SearchResultItem) => void;
  onOpenLocation?: (item: SearchResultItem) => void;
  onViewAllResults: (query: string, filters?: SearchFilters) => void;
}

const DEBOUNCE_MS = 280;

const TYPE_SHORTCUTS = [
  { label: "PDFs", token: "type:pdf", icon: FileText },
  { label: "Images", token: "type:image", icon: ImageIcon },
  { label: "Videos", token: "type:video", icon: Film },
  { label: "Sheets", token: "type:spreadsheet", icon: Table2 },
  { label: "Folders", token: "type:folder", icon: Folder },
  { label: "Starred", token: "is:starred", icon: Star },
];

export function SearchCommandPalette({
  open,
  onOpenChange,
  accountKey,
  mode,
  currentFolderId,
  guestSuggest,
  quickSuggestions = [],
  onSelectResult,
  onOpenLocation,
  onViewAllResults,
}: SearchCommandPaletteProps) {
  const inputRef = useRef<HTMLInputElement>(null);
  const seqRef = useRef(0);
  const abortRef = useRef<AbortController | null>(null);

  const [query, setQuery] = useState("");
  const [results, setResults] = useState<SearchResultItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [syntaxError, setSyntaxError] = useState<string | null>(null);
  const [tookMs, setTookMs] = useState<number | null>(null);
  const [activeIndex, setActiveIndex] = useState(0);
  const [historyVersion, setHistoryVersion] = useState(0);

  useEffect(() => {
    return subscribeSearchHistory(() => setHistoryVersion((v) => v + 1));
  }, []);

  const recentQueries = useMemo(() => {
    void historyVersion;
    return getSearchHistory(accountKey);
  }, [accountKey, historyVersion]);

  const historyDisabled = useMemo(() => {
    void historyVersion;
    return isSearchHistoryDisabled(accountKey);
  }, [accountKey, historyVersion]);

  const highlightTerms = useMemo(() => extractHighlightTerms(query), [query]);

  // Autofocus & lock scroll while open; abort pending requests on close.
  useEffect(() => {
    if (!open) {
      abortRef.current?.abort();
      return;
    }
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    const t = window.setTimeout(() => {
      setActiveIndex(0);
      setSyntaxError(null);
      inputRef.current?.focus();
    }, 20);
    return () => {
      window.clearTimeout(t);
      document.body.style.overflow = prevOverflow;
      abortRef.current?.abort();
    };
  }, [open]);

  // Debounced suggestion fetch with AbortController cancellation & monotonic sequence guard.
  useEffect(() => {
    if (!open) return;
    const trimmed = query.trim();
    if (!trimmed) {
      abortRef.current?.abort();
      return;
    }

    const mySeq = ++seqRef.current;

    const timer = window.setTimeout(async () => {
      abortRef.current?.abort();
      const ac = new AbortController();
      abortRef.current = ac;
      setLoading(true);
      setSyntaxError(null);

      try {
        if (mode === "guest" && guestSuggest) {
          const t0 = performance.now();
          const localItems = await guestSuggest(trimmed);
          if (seqRef.current !== mySeq || ac.signal.aborted) return;
          setResults(localItems.slice(0, 8));
          setTookMs(Math.max(0, Math.round(performance.now() - t0)));
          setActiveIndex(0);
        } else {
          const res = await suggestWorkspace({
            query: trimmed,
            currentFolderId,
            limit: 8,
            signal: ac.signal,
          });
          if (seqRef.current !== mySeq || ac.signal.aborted) return;
          setResults(res.suggestions);
          setTookMs(res.tookMs);
          setActiveIndex(0);
        }
        setSyntaxError(null);
      } catch (err) {
        if (ac.signal.aborted || seqRef.current !== mySeq) return;
        const msg =
          mode === "guest"
            ? err instanceof Error
              ? err.message
              : "Invalid search query."
            : toApiClientError(err).message;
        setSyntaxError(msg);
        setResults([]);
      } finally {
        if (seqRef.current === mySeq && !ac.signal.aborted) {
          setLoading(false);
        }
      }
    }, DEBOUNCE_MS);

    return () => {
      window.clearTimeout(timer);
    };
  }, [open, query, mode, guestSuggest, currentFolderId]);

  // Flat navigable list for ArrowUp/ArrowDown + Enter keyboard control.
  const displayedItems = query.trim() ? results : quickSuggestions.slice(0, 6);

  const commitSearch = useCallback(
    (raw: string, filters?: SearchFilters) => {
      const q = raw.trim();
      if (q) recordSearchQuery(accountKey, q);
      onOpenChange(false);
      onViewAllResults(q, filters);
    },
    [accountKey, onOpenChange, onViewAllResults]
  );

  const handleSelectItem = useCallback(
    (item: SearchResultItem) => {
      if (query.trim()) recordSearchQuery(accountKey, query.trim());
      onOpenChange(false);
      onSelectResult(item);
    },
    [accountKey, onOpenChange, onSelectResult, query]
  );

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        onOpenChange(false);
      } else if (e.key === "ArrowDown") {
        if (displayedItems.length === 0) return;
        e.preventDefault();
        setActiveIndex((prev) => (prev + 1) % displayedItems.length);
      } else if (e.key === "ArrowUp") {
        if (displayedItems.length === 0) return;
        e.preventDefault();
        setActiveIndex((prev) => (prev - 1 + displayedItems.length) % displayedItems.length);
      } else if (e.key === "Enter") {
        const tag = (e.target as HTMLElement | null)?.tagName;
        if (tag === "BUTTON") return;
        e.preventDefault();
        if (query.trim() && displayedItems.length > 0 && displayedItems[activeIndex] && !e.shiftKey) {
          handleSelectItem(displayedItems[activeIndex]);
        } else if (!query.trim() && displayedItems.length > 0 && displayedItems[activeIndex] && e.target !== inputRef.current) {
          handleSelectItem(displayedItems[activeIndex]);
        } else {
          commitSearch(query);
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, displayedItems, activeIndex, query, commitSearch, handleSelectItem, onOpenChange]);

  if (!open) return null;

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label={mode === "guest" ? "Search local demo files" : "Global workspace search"}
      className="fixed inset-0 z-50 flex items-start justify-center bg-black/55 px-3 pt-4 backdrop-blur-[2px] sm:px-6 sm:pt-[11vh]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onOpenChange(false);
      }}
    >
      <div className="flex max-h-[calc(100dvh-2rem)] w-full max-w-2xl flex-col overflow-hidden rounded-2xl border border-border bg-card shadow-2xl sm:max-h-[80dvh] dark:border-zinc-800 dark:bg-zinc-950">
        {/* Input bar */}
        <div className="flex items-center gap-2.5 border-b border-border px-4 py-3 dark:border-zinc-800/90">
          {loading ? (
            <Loader2 className="h-4 w-4 shrink-0 animate-spin text-muted-foreground" />
          ) : (
            <Search className="h-4 w-4 shrink-0 text-muted-foreground" />
          )}
          <input
            ref={inputRef}
            type="text"
            value={query}
            onChange={(e) => {
              const next = e.target.value;
              setQuery(next);
              if (!next.trim()) {
                abortRef.current?.abort();
                setResults([]);
                setLoading(false);
                setSyntaxError(null);
                setTookMs(null);
                setActiveIndex(0);
              }
            }}
            maxLength={256}
            placeholder={
              mode === "guest"
                ? "Search local demo files… (try type:pdf or is:starred)"
                : "Search all files & folders… (try type:pdf size:>10MB)"
            }
            aria-label="Global search query"
            className="min-w-0 flex-1 bg-transparent text-sm text-foreground placeholder:text-muted-foreground focus:outline-none"
          />
          {query && (
            <button
              type="button"
              onClick={() => {
                setQuery("");
                inputRef.current?.focus();
              }}
              aria-label="Clear search query"
              className="rounded-md p-1 text-muted-foreground hover:bg-muted hover:text-foreground cursor-pointer"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => commitSearch(query)}
            className="hidden h-7 gap-1.5 rounded-md px-2.5 text-[11px] sm:inline-flex"
          >
            <SlidersHorizontal className="h-3 w-3" />
            Filters
          </Button>
          <kbd className="hidden rounded border border-border bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground sm:inline-block">
            Esc
          </kbd>
        </div>

        {/* Scrollable body */}
        <div className="min-h-0 flex-1 overflow-y-auto px-2 py-2">
          {mode === "guest" && (
            <div className="mx-2 mb-2 rounded-lg border border-amber-500/25 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-700 dark:text-amber-300">
              Searching browser-local demo storage only — zero cloud API requests.
            </div>
          )}

          {syntaxError && (
            <div
              role="alert"
              className="mx-2 mb-2 flex items-start gap-2 rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
            >
              <AlertCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              <span>{syntaxError}</span>
            </div>
          )}

          {/* Type shortcuts */}
          {!query.trim() && (
            <div className="mb-3 px-2">
              <p className="mb-1.5 text-[10.5px] font-medium uppercase tracking-wider text-muted-foreground">
                Quick filters
              </p>
              <div className="flex flex-wrap gap-1.5">
                {TYPE_SHORTCUTS.map((sc) => {
                  const Icon = sc.icon;
                  return (
                    <button
                      key={sc.token}
                      type="button"
                      onClick={() => {
                        setQuery(`${sc.token} `);
                        inputRef.current?.focus();
                      }}
                      className="inline-flex cursor-pointer items-center gap-1.5 rounded-full border border-border bg-background px-2.5 py-1 text-xs text-foreground transition-colors hover:border-border-strong hover:bg-muted dark:border-zinc-800 dark:bg-zinc-900 dark:hover:bg-zinc-800"
                    >
                      <Icon className="h-3 w-3 text-muted-foreground" />
                      {sc.label}
                    </button>
                  );
                })}
              </div>
            </div>
          )}

          {/* Recent session searches */}
          {!query.trim() && (recentQueries.length > 0 || historyDisabled) && (
            <div className="mb-3 px-2">
              <div className="mb-1 flex items-center justify-between">
                <p className="text-[10.5px] font-medium uppercase tracking-wider text-muted-foreground">
                  Recent searches (this session)
                </p>
                <div className="flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => setSearchHistoryDisabled(accountKey, !historyDisabled)}
                    className="inline-flex cursor-pointer items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground"
                  >
                    <EyeOff className="h-3 w-3" />
                    {historyDisabled ? "Enable" : "Disable"}
                  </button>
                  {recentQueries.length > 0 && (
                    <button
                      type="button"
                      onClick={() => clearSearchHistory(accountKey)}
                      className="inline-flex cursor-pointer items-center gap-1 text-[11px] text-muted-foreground hover:text-destructive"
                    >
                      <Trash2 className="h-3 w-3" />
                      Clear
                    </button>
                  )}
                </div>
              </div>
              {historyDisabled ? (
                <p className="rounded-lg bg-muted/50 px-2.5 py-1.5 text-xs text-muted-foreground">
                  Session search history is disabled for privacy.
                </p>
              ) : (
                <div className="space-y-0.5">
                  {recentQueries.map((rq) => (
                    <div
                      key={rq}
                      className="group flex items-center justify-between rounded-lg px-2 py-1.5 hover:bg-muted/70 dark:hover:bg-zinc-900"
                    >
                      <button
                        type="button"
                        onClick={() => setQuery(rq)}
                        className="flex min-w-0 flex-1 cursor-pointer items-center gap-2 text-left text-xs text-foreground"
                      >
                        <Clock className="h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                        <span className="truncate">{rq}</span>
                      </button>
                      <button
                        type="button"
                        onClick={() => removeSearchHistoryItem(accountKey, rq)}
                        aria-label={`Remove ${rq} from recent searches`}
                        className="cursor-pointer rounded p-0.5 text-muted-foreground opacity-0 transition-opacity hover:text-foreground group-hover:opacity-100"
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {/* Results or quick suggestions */}
          {displayedItems.length > 0 ? (
            <div className="px-1">
              <div className="mb-1 flex items-center justify-between px-2">
                <p className="text-[10.5px] font-medium uppercase tracking-wider text-muted-foreground">
                  {query.trim() ? "Matches" : "Suggested items"}
                </p>
                {tookMs !== null && query.trim() && (
                  <span className="font-mono text-[10px] text-muted-foreground tabular-nums">
                    {tookMs} ms
                  </span>
                )}
              </div>
              <ul role="listbox" className="space-y-0.5">
                {displayedItems.map((item, idx) => {
                  const selected = idx === activeIndex;
                  return (
                    <li key={`${item.itemType}-${item.id}`} role="option" aria-selected={selected}>
                      <div
                        onMouseEnter={() => setActiveIndex(idx)}
                        className={cn(
                          "flex items-center justify-between gap-3 rounded-xl px-2.5 py-2 transition-colors",
                          selected
                            ? "bg-muted text-foreground dark:bg-zinc-900"
                            : "hover:bg-muted/60 dark:hover:bg-zinc-900/60"
                        )}
                      >
                        <button
                          type="button"
                          onClick={() => handleSelectItem(item)}
                          className="flex min-w-0 flex-1 cursor-pointer items-center gap-3 text-left"
                        >
                          {item.itemType === "FOLDER" ? (
                            <Folder className="h-4.5 w-4.5 shrink-0 text-amber-500" />
                          ) : (
                            <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                          )}
                          <div className="min-w-0 flex-1">
                            <div className="flex items-center gap-2">
                              <span className="truncate text-[13px] font-medium text-foreground">
                                {highlightSearchMatch(item.displayName, highlightTerms)}
                              </span>
                              {item.starred && (
                                <Star className="h-3 w-3 shrink-0 fill-amber-400 text-amber-400" />
                              )}
                              {item.matchKind === "FUZZY" && (
                                <Badge variant="outline" className="h-4 px-1 text-[9px] font-normal text-muted-foreground">
                                  Similar
                                </Badge>
                              )}
                            </div>
                            <p className="truncate text-[11px] text-muted-foreground">
                              {formatBreadcrumbPath(item.breadcrumbs)}
                              {item.sizeBytes !== null ? ` · ${formatBytes(item.sizeBytes)}` : ""}
                            </p>
                          </div>
                        </button>
                        {onOpenLocation && item.itemType === "FILE" && (
                          <button
                            type="button"
                            onClick={() => {
                              onOpenChange(false);
                              onOpenLocation(item);
                            }}
                            className="hidden shrink-0 cursor-pointer rounded-md px-2 py-1 text-[11px] text-muted-foreground hover:bg-background hover:text-foreground sm:inline-block"
                          >
                            Locate
                          </button>
                        )}
                      </div>
                    </li>
                  );
                })}
              </ul>
            </div>
          ) : query.trim() && !loading && !syntaxError ? (
            <div className="px-4 py-10 text-center">
              <Search className="mx-auto mb-2 h-7 w-7 text-muted-foreground/60" />
              <p className="text-sm font-medium text-foreground">No matching files or folders</p>
              <p className="mt-1 text-xs text-muted-foreground">
                Try fewer terms, check spelling, or adjust your syntax filters.
              </p>
            </div>
          ) : null}

          {/* Syntax hint footer inside empty body */}
          {!query.trim() && (
            <div className="mt-3 border-t border-border/70 px-3 pt-2.5 dark:border-zinc-800/80">
              <p className="mb-1.5 text-[10.5px] font-medium uppercase tracking-wider text-muted-foreground">
                Search syntax
              </p>
              <div className="flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-muted-foreground">
                {SEARCH_SYNTAX_EXAMPLES.slice(0, 6).map((ex) => (
                  <button
                    key={ex.token}
                    type="button"
                    onClick={() => {
                      setQuery(`${ex.token} `);
                      inputRef.current?.focus();
                    }}
                    className="inline-flex cursor-pointer items-center gap-1 hover:text-foreground"
                  >
                    <code className="rounded bg-muted px-1 py-0.5 font-mono text-[10px] text-foreground dark:bg-zinc-900">
                      {ex.token}
                    </code>
                    <span>{ex.desc}</span>
                  </button>
                ))}
              </div>
            </div>
          )}
        </div>

        {/* Bottom action bar */}
        <footer className="flex items-center justify-between gap-2 border-t border-border bg-muted/30 px-4 py-2 text-[11px] text-muted-foreground dark:border-zinc-800/90 dark:bg-zinc-900/50">
          <div className="hidden items-center gap-3 sm:flex">
            <span>↑↓ navigate</span>
            <span>↵ open</span>
            <span>Esc close</span>
            <span>Stored in memory only</span>
          </div>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            onClick={() => commitSearch(query)}
            className="ml-auto h-7 gap-1.5 px-2.5 text-xs font-medium text-foreground hover:bg-muted dark:hover:bg-zinc-800"
          >
            View all results
            <CornerDownLeft className="h-3.5 w-3.5" />
          </Button>
        </footer>
      </div>
    </div>
  );
}
