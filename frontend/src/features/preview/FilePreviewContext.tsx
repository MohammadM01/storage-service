import {
  createContext,
  lazy,
  Suspense,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import type { PreviewItem, PreviewOpenOptions } from "./types";

const FilePreviewDialog = lazy(() =>
  import("./FilePreviewDialog").then((m) => ({ default: m.FilePreviewDialog }))
);

interface FilePreviewContextValue {
  isOpen: boolean;
  openPreview: (items: PreviewItem[], initialIndex?: number, options?: PreviewOpenOptions) => void;
  closePreview: () => void;
}

const FilePreviewContext = createContext<FilePreviewContextValue>({
  isOpen: false,
  openPreview: () => {},
  closePreview: () => {},
});

/**
 * Shared lazy-loaded fullscreen preview manager supporting both cloud files and browser-local
 * guest demo blobs, keyboard navigation, browser Back button closure, and focus restoration.
 */
export function FilePreviewProvider({ children }: { children: ReactNode }) {
  const [items, setItems] = useState<PreviewItem[]>([]);
  const [currentIndex, setCurrentIndex] = useState(0);
  const [recordAccess, setRecordAccess] = useState(true);
  const [open, setOpen] = useState(false);

  const openerRef = useRef<HTMLElement | null>(null);
  const pushedHistoryRef = useRef(false);

  const closePreview = useCallback(() => {
    setOpen(false);
    setItems([]);
    setCurrentIndex(0);
    if (pushedHistoryRef.current) {
      pushedHistoryRef.current = false;
      if (window.history.state && window.history.state.obstrixPreview) {
        window.history.back();
      }
    }
    const prevEl = openerRef.current;
    openerRef.current = null;
    if (prevEl && document.contains(prevEl)) {
      window.setTimeout(() => prevEl.focus(), 0);
    }
  }, []);

  const openPreview = useCallback(
    (nextItems: PreviewItem[], initialIndex = 0, options?: PreviewOpenOptions) => {
      if (!nextItems.length) return;
      const safeIdx = Math.min(Math.max(0, initialIndex), nextItems.length - 1);
      openerRef.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      setItems(nextItems);
      setCurrentIndex(safeIdx);
      setRecordAccess(options?.recordAccess !== false);
      setOpen(true);
      if (!pushedHistoryRef.current) {
        try {
          window.history.pushState({ ...(window.history.state ?? {}), obstrixPreview: true }, "");
          pushedHistoryRef.current = true;
        } catch {
          pushedHistoryRef.current = false;
        }
      }
    },
    []
  );

  // Close gracefully when the user presses browser Back while preview is open.
  useEffect(() => {
    if (!open) return;
    const onPopState = () => {
      if (pushedHistoryRef.current) {
        pushedHistoryRef.current = false;
        setOpen(false);
        setItems([]);
        setCurrentIndex(0);
        const prevEl = openerRef.current;
        openerRef.current = null;
        if (prevEl && document.contains(prevEl)) {
          window.setTimeout(() => prevEl.focus(), 0);
        }
      }
    };
    window.addEventListener("popstate", onPopState);
    return () => window.removeEventListener("popstate", onPopState);
  }, [open]);

  return (
    <FilePreviewContext.Provider value={{ isOpen: open, openPreview, closePreview }}>
      {children}
      {open && items[currentIndex] && (
        <Suspense fallback={null}>
          <FilePreviewDialog
            items={items}
            currentIndex={currentIndex}
            recordAccess={recordAccess}
            onIndexChange={setCurrentIndex}
            onClose={closePreview}
          />
        </Suspense>
      )}
    </FilePreviewContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useFilePreview() {
  return useContext(FilePreviewContext);
}
