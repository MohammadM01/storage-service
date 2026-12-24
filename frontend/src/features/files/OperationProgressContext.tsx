import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { useAuth } from "@/features/auth/AuthContext";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import { toApiClientError } from "@/lib/errors";
import { FILES_QUERY_KEY, TRASH_QUERY_KEY } from "./api";
import { FOLDERS_QUERY_KEY } from "./foldersApi";
import {
  cancelOperation,
  isOperationActive,
  listRecentOperations,
  retryOperation,
  type OperationResult,
} from "./operationsApi";

interface OperationProgressContextValue {
  operations: OperationResult[];
  activeCount: number;
  drawerRequested: boolean;
  clearDrawerRequest: () => void;
  trackOperation: (op: OperationResult, openDrawer?: boolean) => void;
  cancel: (operationId: string) => Promise<void>;
  retry: (operationId: string) => Promise<void>;
  dismiss: (operationId: string) => void;
  refreshNow: () => Promise<void>;
}

const OperationProgressContext = createContext<OperationProgressContextValue | null>(null);

const POLL_INTERVAL_MS = 1_500;
const DISMISSED_STORAGE_KEY = "obstrix-dismissed-ops";

function loadDismissed(userId: string | undefined): Set<string> {
  if (!userId) return new Set();
  try {
    const raw = window.sessionStorage.getItem(`${DISMISSED_STORAGE_KEY}:${userId}`);
    if (!raw) return new Set();
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? new Set(parsed.filter((x) => typeof x === "string")) : new Set();
  } catch {
    return new Set();
  }
}

function saveDismissed(userId: string | undefined, ids: Set<string>) {
  if (!userId) return;
  try {
    window.sessionStorage.setItem(
      `${DISMISSED_STORAGE_KEY}:${userId}`,
      JSON.stringify(Array.from(ids).slice(-50))
    );
  } catch {
    // Non-fatal.
  }
}

export function OperationProgressProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const eligible =
    Boolean(user) &&
    Boolean(user?.emailVerified) &&
    user?.approvalStatus === "APPROVED";

  const [operations, setOperations] = useState<OperationResult[]>([]);
  const [drawerRequested, setDrawerRequested] = useState(false);
  const dismissedRef = useRef<Set<string>>(loadDismissed(user?.userId));
  const prevActiveIdsRef = useRef<Set<string>>(new Set());

  const invalidateWorkspace = useCallback(async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: TRASH_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
    ]);
  }, [queryClient]);

  const applyServerList = useCallback(
    (list: OperationResult[]) => {
      const nextActive = new Set<string>();
      let anyJustFinished = false;
      for (const op of list) {
        if (isOperationActive(op)) {
          nextActive.add(op.operationId);
          // Re-surface if a previously dismissed op was retried and became active again.
          dismissedRef.current.delete(op.operationId);
        } else if (prevActiveIdsRef.current.has(op.operationId)) {
          anyJustFinished = true;
        }
      }
      prevActiveIdsRef.current = nextActive;
      const visible = list.filter(
        (op) => isOperationActive(op) || !dismissedRef.current.has(op.operationId)
      );
      setOperations(visible);
      if (anyJustFinished) {
        void invalidateWorkspace();
      }
    },
    [invalidateWorkspace]
  );

  const refreshNow = useCallback(async () => {
    if (!eligible) return;
    try {
      const list = await listRecentOperations();
      applyServerList(list);
    } catch {
      // Transient polling errors do not disrupt active workspace.
    }
  }, [applyServerList, eligible]);

  // Initial load on mount / after page refresh restores ongoing async operations.
  useEffect(() => {
    if (!eligible) return;
    let active = true;
    listRecentOperations()
      .then((list) => {
        if (!active) return;
        applyServerList(list);
        if (list.some(isOperationActive)) {
          setDrawerRequested(true);
        }
      })
      .catch(() => {});
    return () => {
      active = false;
    };
  }, [eligible, applyServerList]);

  const hasActive = operations.some(isOperationActive);

  // Bounded polling ONLY while at least one operation is active.
  useEffect(() => {
    if (!eligible || !hasActive) return;
    let cancelled = false;
    let timer: number | undefined;
    const tick = async () => {
      try {
        const list = await listRecentOperations();
        if (cancelled) return;
        applyServerList(list);
        if (list.some(isOperationActive)) {
          timer = window.setTimeout(() => void tick(), POLL_INTERVAL_MS);
        }
      } catch {
        if (!cancelled) {
          timer = window.setTimeout(() => void tick(), POLL_INTERVAL_MS * 2);
        }
      }
    };
    timer = window.setTimeout(() => void tick(), POLL_INTERVAL_MS);
    return () => {
      cancelled = true;
      if (timer !== undefined) window.clearTimeout(timer);
    };
  }, [eligible, hasActive, applyServerList]);

  const trackOperation = useCallback((op: OperationResult, openDrawer = false) => {
    dismissedRef.current.delete(op.operationId);
    saveDismissed(user?.userId, dismissedRef.current);
    if (isOperationActive(op)) {
      prevActiveIdsRef.current.add(op.operationId);
    }
    setOperations((prev) => {
      const rest = prev.filter((it) => it.operationId !== op.operationId);
      return [op, ...rest].slice(0, 20);
    });
    if (openDrawer || isOperationActive(op)) {
      setDrawerRequested(true);
    }
  }, [user?.userId]);

  const cancel = useCallback(
    async (operationId: string) => {
      try {
        const updated = await cancelOperation(operationId);
        trackOperation(updated, false);
        toast.info(
          updated.operationState === "CANCELLING"
            ? "Cancellation requested; finishing current step safely…"
            : "Operation cancelled"
        );
        await invalidateWorkspace();
      } catch (err) {
        toast.error(toApiClientError(err).message);
      }
    },
    [trackOperation, invalidateWorkspace]
  );

  const retry = useCallback(
    async (operationId: string) => {
      try {
        const updated = await retryOperation(operationId);
        trackOperation(updated, true);
        toast.success("Retrying failed items");
      } catch (err) {
        toast.error(toApiClientError(err).message);
      }
    },
    [trackOperation]
  );

  const dismiss = useCallback(
    (operationId: string) => {
      dismissedRef.current.add(operationId);
      saveDismissed(user?.userId, dismissedRef.current);
      setOperations((prev) => prev.filter((op) => op.operationId !== operationId));
    },
    [user?.userId]
  );

  const clearDrawerRequest = useCallback(() => setDrawerRequested(false), []);
  const activeCount = operations.filter(isOperationActive).length;

  return (
    <OperationProgressContext.Provider
      value={{
        operations,
        activeCount,
        drawerRequested,
        clearDrawerRequest,
        trackOperation,
        cancel,
        retry,
        dismiss,
        refreshNow,
      }}
    >
      {children}
    </OperationProgressContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useOperationProgress(): OperationProgressContextValue {
  const ctx = useContext(OperationProgressContext);
  if (!ctx) throw new Error("useOperationProgress must be used within OperationProgressProvider");
  return ctx;
}
