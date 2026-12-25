import { useEffect, useRef, useState } from "react";
import { AlertCircle, Loader2, PictureInPicture2, RotateCcw } from "lucide-react";
import { Button } from "@/components/ui/button";

interface VideoPreviewProps {
  url: string;
  onAuthExpired?: () => boolean;
  onToggleFullscreen?: () => void;
}

interface PlaybackSnapshot {
  time: number;
  wasPlaying: boolean;
  speed: number;
  volume: number;
  muted: boolean;
}

const SPEEDS = [0.75, 1, 1.25, 1.5, 2];
const SEEK_STEP_SECONDS = 5;

export function VideoPreview({
  url,
  onAuthExpired,
  onToggleFullscreen,
}: VideoPreviewProps) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const snapshotRef = useRef<PlaybackSnapshot | null>(null);
  const prevUrlRef = useRef<string>(url);
  const mountedRef = useRef(true);
  const [buffering, setBuffering] = useState(false);
  const [playbackError, setPlaybackError] = useState<string | null>(null);
  const [speed, setSpeed] = useState(1);
  const [pipSupported] = useState(
    () => typeof document !== "undefined" && Boolean(document.pictureInPictureEnabled)
  );

  // Manage media element lifecycle cleanly (StrictMode-safe):
  // - Restore `src` on effect (re-)mount so React StrictMode double-invoke never strands <video> without src.
  // - Snapshot playback state before switching to a renewed URL.
  // - Pause + remove src + load() in cleanup so closing releases decoded buffers immediately.
  useEffect(() => {
    mountedRef.current = true;
    const el = videoRef.current;
    if (!el) return;
    if (prevUrlRef.current !== url) {
      prevUrlRef.current = url;
      setPlaybackError(null);
      setBuffering(false);
    }
    if (el.getAttribute("src") !== url) {
      el.setAttribute("src", url);
      el.load();
    }
    return () => {
      mountedRef.current = false;
      if (Number.isFinite(el.currentTime) && el.currentTime > 0 && !snapshotRef.current) {
        snapshotRef.current = {
          time: el.currentTime,
          wasPlaying: !el.paused && !el.ended,
          speed: el.playbackRate || 1,
          volume: el.volume,
          muted: el.muted,
        };
      }
      el.pause();
      el.removeAttribute("src");
      el.load();
    };
  }, [url]);

  // Keyboard shortcuts: Space (play/pause), Left/Right (seek ±5s), M (mute), F (fullscreen).
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const el = videoRef.current;
      if (!el || playbackError) return;
      const target = e.target as HTMLElement | null;
      const tag = target?.tagName ?? "";
      if (
        tag === "INPUT" ||
        tag === "TEXTAREA" ||
        tag === "SELECT" ||
        target?.isContentEditable
      ) {
        return;
      }
      // Keep Space working naturally on buttons/links in the toolbar and speed controls.
      if (e.key === " " && (tag === "BUTTON" || tag === "A")) {
        return;
      }
      if (e.metaKey || e.ctrlKey || e.altKey) return;

      if (e.key === " ") {
        e.preventDefault();
        e.stopPropagation();
        if (el.paused || el.ended) {
          void el.play().catch(() => {});
        } else {
          el.pause();
        }
      } else if (e.key === "ArrowLeft" && !e.shiftKey) {
        e.preventDefault();
        e.stopPropagation();
        el.currentTime = Math.max(0, (el.currentTime || 0) - SEEK_STEP_SECONDS);
      } else if (e.key === "ArrowRight" && !e.shiftKey) {
        e.preventDefault();
        e.stopPropagation();
        const maxTime = Number.isFinite(el.duration) ? el.duration : (el.currentTime || 0) + SEEK_STEP_SECONDS;
        el.currentTime = Math.min(maxTime, (el.currentTime || 0) + SEEK_STEP_SECONDS);
      } else if (e.key === "m" || e.key === "M") {
        e.preventDefault();
        e.stopPropagation();
        el.muted = !el.muted;
      } else if ((e.key === "f" || e.key === "F") && onToggleFullscreen) {
        e.preventDefault();
        e.stopPropagation();
        onToggleFullscreen();
      }
    };
    // Capture phase prevents native <video controls> from double-toggling Space play/pause.
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [playbackError, onToggleFullscreen]);

  const handleSpeedChange = (next: number) => {
    setSpeed(next);
    if (videoRef.current) videoRef.current.playbackRate = next;
  };

  const handleRetry = () => {
    setPlaybackError(null);
    setBuffering(true);
    const el = videoRef.current;
    if (el) {
      el.load();
    }
  };

  const togglePip = async () => {
    const el = videoRef.current;
    if (!el || !document.pictureInPictureEnabled) return;
    try {
      if (document.pictureInPictureElement) {
        await document.exitPictureInPicture();
      } else {
        await el.requestPictureInPicture();
      }
    } catch {
      // Ignore PiP rejection silently.
    }
  };

  return (
    <div className="flex h-full w-full flex-col items-center justify-center bg-zinc-950 p-3 sm:p-6">
      <div className="relative flex w-full max-w-5xl items-center justify-center overflow-hidden rounded-xl border border-zinc-800/80 bg-black shadow-2xl">
        <video
          ref={videoRef}
          src={url}
          controls
          controlsList="nodownload"
          preload="metadata"
          playsInline
          onLoadedMetadata={(e) => {
            if (!mountedRef.current) return;
            const el = e.currentTarget;
            setBuffering(false);
            setPlaybackError(null);
            const snap = snapshotRef.current;
            if (snap) {
              el.playbackRate = snap.speed;
              el.volume = snap.volume;
              el.muted = snap.muted;
              if (snap.time > 0 && Number.isFinite(el.duration)) {
                el.currentTime = Math.min(snap.time, Math.max(0, el.duration - 0.1));
              }
              if (snap.wasPlaying) {
                void el.play().catch(() => {});
              }
              snapshotRef.current = null;
            } else {
              el.playbackRate = speed;
            }
          }}
          onLoadedData={() => setBuffering(false)}
          onWaiting={() => setBuffering(true)}
          onSeeking={() => setBuffering(true)}
          onSeeked={() => setBuffering(false)}
          onCanPlay={() => setBuffering(false)}
          onPlaying={() => setBuffering(false)}
          onRateChange={(e) => setSpeed(e.currentTarget.playbackRate)}
          onError={(e) => {
            if (!mountedRef.current) return;
            const el = e.currentTarget;
            const errCode = el.error?.code;
            // Save current playback state before asking parent to renew presigned URL.
            if (onAuthExpired) {
              snapshotRef.current = {
                time: Number.isFinite(el.currentTime) ? el.currentTime : 0,
                wasPlaying: !el.paused && !el.ended,
                speed: el.playbackRate || speed,
                volume: el.volume,
                muted: el.muted,
              };
              const renewing = onAuthExpired();
              if (renewing) {
                setBuffering(true);
                return;
              }
              snapshotRef.current = null;
            }
            setBuffering(false);
            if (errCode === MediaError.MEDIA_ERR_DECODE) {
              setPlaybackError(
                "This video could not be decoded. The file may be corrupted or use an unsupported codec."
              );
            } else if (errCode === MediaError.MEDIA_ERR_SRC_NOT_SUPPORTED) {
              setPlaybackError(
                "This video format or codec is not supported by your browser. You can download it to view locally."
              );
            } else if (errCode === MediaError.MEDIA_ERR_NETWORK) {
              setPlaybackError(
                "A network error interrupted video playback. Check your connection and try again."
              );
            } else {
              setPlaybackError(
                "Unable to play this video right now. Try again or download it instead."
              );
            }
          }}
          className={`max-h-[74vh] w-full object-contain outline-none ${
            playbackError ? "invisible" : ""
          }`}
        />
        {buffering && !playbackError && (
          <div
            role="status"
            aria-label="Buffering video"
            className="pointer-events-none absolute inset-0 flex flex-col items-center justify-center gap-2 bg-zinc-950/40"
          >
            <Loader2 className="h-8 w-8 animate-spin text-zinc-200" />
            <span className="text-xs text-zinc-300">Buffering…</span>
          </div>
        )}
        {playbackError && (
          <div
            role="alert"
            className="absolute inset-0 flex flex-col items-center justify-center gap-3 bg-zinc-950/95 p-6 text-center"
          >
            <AlertCircle className="h-10 w-10 text-rose-400" />
            <p className="text-sm font-medium text-zinc-100">Video playback failed</p>
            <p className="max-w-sm text-xs leading-relaxed text-zinc-400">{playbackError}</p>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={handleRetry}
              className="mt-1 border-zinc-700 bg-zinc-900 text-xs text-zinc-100 hover:bg-zinc-800 hover:text-white"
            >
              <RotateCcw className="mr-1.5 h-3.5 w-3.5" />
              Retry playback
            </Button>
          </div>
        )}
      </div>

      <div className="mt-3 flex flex-wrap items-center justify-center gap-2">
        <div className="inline-flex items-center gap-1 rounded-full border border-zinc-800 bg-zinc-900/95 px-2.5 py-1 text-xs text-zinc-300">
          <span className="mr-0.5 text-zinc-500">Speed</span>
          {SPEEDS.map((s) => (
            <button
              key={s}
              type="button"
              onClick={() => handleSpeedChange(s)}
              aria-pressed={speed === s}
              className={`cursor-pointer rounded-full px-2 py-0.5 font-mono transition-colors ${
                speed === s
                  ? "bg-zinc-100 font-semibold text-zinc-950"
                  : "text-zinc-300 hover:bg-zinc-800 hover:text-white"
              }`}
            >
              {s}×
            </button>
          ))}
          {pipSupported && (
            <>
              <div className="mx-1 h-4 w-px bg-zinc-800" />
              <Button
                type="button"
                variant="ghost"
                size="sm"
                className="h-6 rounded-full px-2 text-xs text-zinc-200 hover:bg-zinc-800 hover:text-white"
                onClick={() => void togglePip()}
              >
                <PictureInPicture2 className="mr-1 h-3.5 w-3.5" />
                PiP
              </Button>
            </>
          )}
        </div>
        <span className="hidden text-[11px] text-zinc-500 md:inline">
          Space play/pause · ←/→ seek · M mute · F fullscreen
        </span>
      </div>
    </div>
  );
}
