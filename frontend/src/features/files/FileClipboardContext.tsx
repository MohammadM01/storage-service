import { createContext, useCallback, useContext, useState, type ReactNode } from "react";
import type { OperationTarget } from "./operationsApi";

export type ClipboardMode = "cut" | "copy";

export interface ClipboardItem extends OperationTarget {
  displayName: string;
}

export interface FileClipboardState {
  mode: ClipboardMode;
  items: ClipboardItem[];
  sourceFolderId: string | null;
}

interface FileClipboardContextValue {
  clipboard: FileClipboardState | null;
  setCut: (items: ClipboardItem[], sourceFolderId: string | null) => void;
  setCopy: (items: ClipboardItem[], sourceFolderId: string | null) => void;
  clearClipboard: () => void;
  isCut: (entryType: "FILE" | "FOLDER", id: string) => boolean;
}

const FileClipboardContext = createContext<FileClipboardContextValue | null>(null);

/**
 * Strictly in-memory, user-scoped internal clipboard.
 * Mounted under a key of user?.userId ?? "anon" so logout or account switches reset it automatically.
 */
export function FileClipboardProvider({ children }: { children: ReactNode }) {
  const [clipboard, setClipboard] = useState<FileClipboardState | null>(null);

  const setCut = useCallback((items: ClipboardItem[], sourceFolderId: string | null) => {
    if (items.length === 0) return;
    setClipboard({ mode: "cut", items, sourceFolderId });
  }, []);

  const setCopy = useCallback((items: ClipboardItem[], sourceFolderId: string | null) => {
    if (items.length === 0) return;
    setClipboard({ mode: "copy", items, sourceFolderId });
  }, []);

  const clearClipboard = useCallback(() => {
    setClipboard(null);
  }, []);

  const isCut = useCallback(
    (entryType: "FILE" | "FOLDER", id: string) =>
      Boolean(
        clipboard &&
          clipboard.mode === "cut" &&
          clipboard.items.some((item) => item.entryType === entryType && item.id === id)
      ),
    [clipboard]
  );

  return (
    <FileClipboardContext.Provider value={{ clipboard, setCut, setCopy, clearClipboard, isCut }}>
      {children}
    </FileClipboardContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useFileClipboard(): FileClipboardContextValue {
  const ctx = useContext(FileClipboardContext);
  if (!ctx) throw new Error("useFileClipboard must be used within FileClipboardProvider");
  return ctx;
}
