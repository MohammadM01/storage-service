/**
 * Strictly in-memory, session-scoped recent search history store.
 * Private search terms are NEVER persisted to localStorage, sessionStorage, URLs, or logs.
 * Isolated per account key and cleared immediately on logout or account switch.
 */
const MAX_HISTORY_ITEMS = 10;

const historyByAccount = new Map<string, string[]>();
const disabledByAccount = new Map<string, boolean>();
const listeners = new Set<() => void>();

function emit() {
  for (const fn of listeners) fn();
}

export function subscribeSearchHistory(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function getSearchHistory(accountKey: string): string[] {
  return historyByAccount.get(accountKey) ?? [];
}

export function isSearchHistoryDisabled(accountKey: string): boolean {
  return Boolean(disabledByAccount.get(accountKey));
}

export function setSearchHistoryDisabled(accountKey: string, disabled: boolean): void {
  disabledByAccount.set(accountKey, disabled);
  if (disabled) {
    historyByAccount.delete(accountKey);
  }
  emit();
}

export function recordSearchQuery(accountKey: string, rawQuery: string): void {
  if (!accountKey || isSearchHistoryDisabled(accountKey)) return;
  const trimmed = rawQuery.trim();
  if (!trimmed || trimmed.length > 256) return;
  const existing = historyByAccount.get(accountKey) ?? [];
  const next = [
    trimmed,
    ...existing.filter((q) => q.toLowerCase() !== trimmed.toLowerCase()),
  ].slice(0, MAX_HISTORY_ITEMS);
  historyByAccount.set(accountKey, next);
  emit();
}

export function removeSearchHistoryItem(accountKey: string, query: string): void {
  const existing = historyByAccount.get(accountKey);
  if (!existing) return;
  historyByAccount.set(
    accountKey,
    existing.filter((q) => q !== query)
  );
  emit();
}

export function clearSearchHistory(accountKey?: string): void {
  if (accountKey) {
    historyByAccount.delete(accountKey);
  } else {
    historyByAccount.clear();
  }
  emit();
}

export function clearAllAccountSearchState(): void {
  historyByAccount.clear();
  disabledByAccount.clear();
  emit();
}
