import { useEffect, useRef, useState } from "react";
import { AlertCircle, ChevronLeft, ChevronRight, Lock, ZoomIn, ZoomOut } from "lucide-react";
import * as pdfjsLib from "pdfjs-dist";
import workerUrl from "pdfjs-dist/build/pdf.worker.min.mjs?url";
import { Button } from "@/components/ui/button";
import { Progress } from "@/components/ui/progress";
import { Skeleton } from "@/components/ui/skeleton";

pdfjsLib.GlobalWorkerOptions.workerSrc = workerUrl;

interface PdfPreviewProps {
  url: string;
  withCredentials?: boolean;
  onAuthExpired?: () => void;
}

export function PdfPreview({ url, withCredentials = false, onAuthExpired }: PdfPreviewProps) {
  const containerRef = useRef<HTMLDivElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const docRef = useRef<pdfjsLib.PDFDocumentProxy | null>(null);
  const renderTaskRef = useRef<pdfjsLib.RenderTask | null>(null);

  const [numPages, setNumPages] = useState(0);
  const [pageNumber, setPageNumber] = useState(1);
  const [zoom, setZoom] = useState(1);
  const [fitWidth, setFitWidth] = useState(true);
  const [loadProgress, setLoadProgress] = useState(0);
  const [loading, setLoading] = useState(true);
  const [errorKind, setErrorKind] = useState<"none" | "password" | "corrupt">("none");
  const [errorMsg, setErrorMsg] = useState("");
  const [rendering, setRendering] = useState(false);

  useEffect(() => {
    let cancelled = false;

    const loadingTask = pdfjsLib.getDocument({
      url,
      withCredentials,
      // Strict security hardening: disable auto-fetch prefetching and remote font fetches.
      disableAutoFetch: true,
      disableStream: false,
      useSystemFonts: true,
    });

    loadingTask.onProgress = (p: { loaded: number; total?: number }) => {
      if (cancelled) return;
      if (p.total && p.total > 0) {
        setLoadProgress(Math.min(100, Math.round((p.loaded / p.total) * 100)));
      }
    };

    loadingTask.promise
      .then((doc) => {
        if (cancelled) {
          void loadingTask.destroy();
          return;
        }
        docRef.current = doc;
        setNumPages(doc.numPages);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (cancelled) return;
        const name = err instanceof Error ? err.name : "";
        const msg = err instanceof Error ? err.message : "Could not load PDF.";
        if (name === "PasswordException") {
          setErrorKind("password");
          setErrorMsg("This PDF is password-protected. Download it to open with your password.");
        } else if (msg.includes("403") || msg.includes("401")) {
          onAuthExpired?.();
          setErrorKind("corrupt");
          setErrorMsg("Preview link expired. Renewing access…");
        } else {
          setErrorKind("corrupt");
          setErrorMsg("This PDF document could not be rendered safely. Try downloading it instead.");
        }
        setLoading(false);
      });

    return () => {
      cancelled = true;
      renderTaskRef.current?.cancel();
      void loadingTask.destroy();
      docRef.current = null;
    };
  }, [url, withCredentials, onAuthExpired]);

  useEffect(() => {
    const doc = docRef.current;
    const canvas = canvasRef.current;
    if (!doc || !canvas || loading || numPages === 0) return;

    let cancelled = false;
    setRendering(true);

    renderTaskRef.current?.cancel();
    doc
      .getPage(pageNumber)
      .then((page) => {
        if (cancelled) return;
        const baseViewport = page.getViewport({ scale: 1 });
        const containerW = containerRef.current?.clientWidth
          ? Math.max(280, containerRef.current.clientWidth - 48)
          : 760;
        const scale = fitWidth
          ? Math.min(2.5, Math.max(0.5, containerW / baseViewport.width)) * zoom
          : Math.min(3, Math.max(0.5, zoom));
        const dpr = Math.min(window.devicePixelRatio || 1, 2);
        const viewport = page.getViewport({ scale });

        canvas.width = Math.floor(viewport.width * dpr);
        canvas.height = Math.floor(viewport.height * dpr);
        canvas.style.width = `${Math.floor(viewport.width)}px`;
        canvas.style.height = `${Math.floor(viewport.height)}px`;

        const ctx = canvas.getContext("2d");
        if (!ctx) return;
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

        const task = page.render({ canvasContext: ctx, viewport, canvas });
        renderTaskRef.current = task;
        return task.promise;
      })
      .then(() => {
        if (!cancelled) setRendering(false);
      })
      .catch(() => {
        if (!cancelled) setRendering(false);
      });

    return () => {
      cancelled = true;
      renderTaskRef.current?.cancel();
    };
  }, [pageNumber, zoom, fitWidth, loading, numPages]);

  if (loading) {
    return (
      <div className="flex h-full w-full flex-col items-center justify-center gap-4 p-8">
        <Skeleton className="h-[60vh] w-full max-w-2xl rounded-lg bg-zinc-800" />
        <div className="w-64 space-y-2 text-center">
          <Progress value={loadProgress || 20} className="h-1.5 bg-zinc-800" />
          <p className="text-xs text-zinc-400 tabular-nums">
            Loading PDF{loadProgress > 0 ? ` (${loadProgress}%)` : "…"}
          </p>
        </div>
      </div>
    );
  }

  if (errorKind !== "none") {
    return (
      <div className="flex h-full w-full items-center justify-center p-8">
        <div className="max-w-md rounded-2xl border border-zinc-800 bg-zinc-900 p-6 text-center text-zinc-200">
          <div className="mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-xl bg-zinc-800">
            {errorKind === "password" ? (
              <Lock className="h-6 w-6 text-amber-400" />
            ) : (
              <AlertCircle className="h-6 w-6 text-rose-400" />
            )}
          </div>
          <h3 className="text-sm font-semibold">
            {errorKind === "password" ? "Password-protected PDF" : "Unable to preview PDF"}
          </h3>
          <p className="mt-1.5 text-xs leading-relaxed text-zinc-400">{errorMsg}</p>
        </div>
      </div>
    );
  }

  return (
    <div className="flex h-full w-full flex-col">
      <div ref={containerRef} className="flex-1 overflow-auto p-6">
        <div className="mx-auto flex justify-center">
          <canvas
            ref={canvasRef}
            className={`rounded bg-white shadow-2xl transition-opacity duration-150 ${
              rendering ? "opacity-80" : "opacity-100"
            }`}
          />
        </div>
      </div>

      {/* Bottom floating PDF controls */}
      <div className="pointer-events-none flex justify-center pb-4">
        <div className="pointer-events-auto inline-flex flex-wrap items-center gap-1 rounded-full border border-zinc-700/80 bg-zinc-900/90 px-2.5 py-1 text-zinc-200 shadow-lg backdrop-blur">
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Previous page"
            disabled={pageNumber <= 1}
            onClick={() => setPageNumber((p) => Math.max(1, p - 1))}
          >
            <ChevronLeft className="h-4 w-4" />
          </Button>
          <span className="flex items-center gap-1.5 px-1 text-xs tabular-nums">
            <input
              type="number"
              min={1}
              max={numPages}
              aria-label="Current page"
              value={pageNumber}
              onChange={(e) => {
                const next = Number.parseInt(e.target.value, 10);
                if (Number.isFinite(next) && next >= 1 && next <= numPages) {
                  setPageNumber(next);
                }
              }}
              className="h-6 w-12 rounded border border-zinc-700 bg-zinc-950 text-center font-mono text-xs text-zinc-100 focus:outline-none focus:ring-1 focus:ring-[#3FC1C9]"
            />
            <span className="text-zinc-400">/ {numPages}</span>
          </span>
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Next page"
            disabled={pageNumber >= numPages}
            onClick={() => setPageNumber((p) => Math.min(numPages, p + 1))}
          >
            <ChevronRight className="h-4 w-4" />
          </Button>

          <div className="mx-1 h-4 w-px bg-zinc-700" />
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Zoom out"
            disabled={zoom <= 0.5}
            onClick={() => {
              setFitWidth(true);
              setZoom((z) => Math.max(0.5, Math.round((z - 0.15) * 100) / 100));
            }}
          >
            <ZoomOut className="h-4 w-4" />
          </Button>
          <span className="min-w-[3rem] text-center font-mono text-xs tabular-nums">
            {Math.round(zoom * 100)}%
          </span>
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Zoom in"
            disabled={zoom >= 2.5}
            onClick={() => {
              setFitWidth(true);
              setZoom((z) => Math.min(2.5, Math.round((z + 0.15) * 100) / 100));
            }}
          >
            <ZoomIn className="h-4 w-4" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-8 rounded-full px-2.5 text-xs text-zinc-200 hover:bg-zinc-800 hover:text-white"
            onClick={() => {
              setFitWidth(true);
              setZoom(1);
            }}
          >
            Fit width
          </Button>
        </div>
      </div>
    </div>
  );
}
