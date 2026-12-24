import { useRef, useState, type PointerEvent, type WheelEvent } from "react";
import { RotateCw, ZoomIn, ZoomOut, Maximize2 } from "lucide-react";
import { Button } from "@/components/ui/button";

interface ImagePreviewProps {
  url: string;
  filename: string;
  onError?: () => void;
}

const MIN_ZOOM = 0.5;
const MAX_ZOOM = 5;

export function ImagePreview({ url, filename, onError }: ImagePreviewProps) {
  const [zoom, setZoom] = useState(1);
  const [rotation, setRotation] = useState(0);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const [loaded, setLoaded] = useState(false);
  const [dims, setDims] = useState<{ w: number; h: number } | null>(null);
  const dragRef = useRef<{ startX: number; startY: number; origX: number; origY: number } | null>(null);

  const clampZoom = (v: number) => Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, Math.round(v * 100) / 100));

  const handleReset = () => {
    setZoom(1);
    setOffset({ x: 0, y: 0 });
  };

  const handleWheel = (e: WheelEvent<HTMLDivElement>) => {
    if (!e.ctrlKey && !e.metaKey && zoom === 1) return;
    e.preventDefault();
    const delta = e.deltaY < 0 ? 0.25 : -0.25;
    setZoom((z) => {
      const next = clampZoom(z + delta);
      if (next <= 1) setOffset({ x: 0, y: 0 });
      return next;
    });
  };

  const handlePointerDown = (e: PointerEvent<HTMLDivElement>) => {
    if (zoom <= 1) return;
    e.currentTarget.setPointerCapture(e.pointerId);
    dragRef.current = { startX: e.clientX, startY: e.clientY, origX: offset.x, origY: offset.y };
  };

  const handlePointerMove = (e: PointerEvent<HTMLDivElement>) => {
    if (!dragRef.current) return;
    setOffset({
      x: dragRef.current.origX + (e.clientX - dragRef.current.startX),
      y: dragRef.current.origY + (e.clientY - dragRef.current.startY),
    });
  };

  const handlePointerUp = () => {
    dragRef.current = null;
  };

  return (
    <div className="relative flex h-full w-full flex-col">
      <div
        onWheel={handleWheel}
        onPointerDown={handlePointerDown}
        onPointerMove={handlePointerMove}
        onPointerUp={handlePointerUp}
        onPointerCancel={handlePointerUp}
        onDoubleClick={() => (zoom === 1 ? setZoom(2) : handleReset())}
        className={`flex flex-1 items-center justify-center overflow-hidden p-4 select-none ${
          zoom > 1 ? "cursor-grab active:cursor-grabbing" : "cursor-zoom-in"
        }`}
      >
        <img
          src={url}
          alt={filename}
          draggable={false}
          referrerPolicy="no-referrer"
          decoding="async"
          onLoad={(e) => {
            setLoaded(true);
            setDims({ w: e.currentTarget.naturalWidth, h: e.currentTarget.naturalHeight });
          }}
          onError={() => onError?.()}
          style={{
            transform: `translate(${offset.x}px, ${offset.y}px) scale(${zoom}) rotate(${rotation}deg)`,
          }}
          className={`max-h-full max-w-full rounded-md object-contain shadow-2xl transition-transform duration-150 motion-reduce:transition-none ${
            loaded ? "opacity-100" : "opacity-0"
          }`}
        />
      </div>

      {/* Bottom floating image controls */}
      <div className="pointer-events-none flex justify-center pb-4">
        <div className="pointer-events-auto inline-flex items-center gap-1 rounded-full border border-zinc-700/80 bg-zinc-900/90 px-2 py-1 text-zinc-200 shadow-lg backdrop-blur">
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Zoom out"
            disabled={zoom <= MIN_ZOOM}
            onClick={() => setZoom((z) => {
              const next = clampZoom(z - 0.25);
              if (next <= 1) setOffset({ x: 0, y: 0 });
              return next;
            })}
          >
            <ZoomOut className="h-4 w-4" />
          </Button>
          <span className="min-w-[3.25rem] text-center font-mono text-xs tabular-nums">
            {Math.round(zoom * 100)}%
          </span>
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Zoom in"
            disabled={zoom >= MAX_ZOOM}
            onClick={() => setZoom((z) => clampZoom(z + 0.25))}
          >
            <ZoomIn className="h-4 w-4" />
          </Button>
          <div className="mx-1 h-4 w-px bg-zinc-700" />
          <Button
            type="button"
            variant="ghost"
            size="icon"
            className="h-8 w-8 rounded-full text-zinc-200 hover:bg-zinc-800 hover:text-white"
            aria-label="Rotate clockwise"
            onClick={() => setRotation((r) => (r + 90) % 360)}
          >
            <RotateCw className="h-4 w-4" />
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="h-8 rounded-full px-2.5 text-xs text-zinc-200 hover:bg-zinc-800 hover:text-white"
            onClick={handleReset}
          >
            <Maximize2 className="mr-1 h-3.5 w-3.5" />
            Fit
          </Button>
          {dims && (
            <>
              <div className="mx-1 hidden h-4 w-px bg-zinc-700 sm:block" />
              <span className="hidden px-1.5 font-mono text-[11px] text-zinc-400 tabular-nums sm:inline">
                {dims.w}×{dims.h}
              </span>
            </>
          )}
        </div>
      </div>
    </div>
  );
}
