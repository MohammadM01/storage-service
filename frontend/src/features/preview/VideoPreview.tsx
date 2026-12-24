import { useEffect, useRef, useState } from "react";
import { Loader2, PictureInPicture2 } from "lucide-react";
import { Button } from "@/components/ui/button";

interface VideoPreviewProps {
  url: string;
  onAuthExpired?: () => void;
}

const SPEEDS = [0.75, 1, 1.25, 1.5, 2];

export function VideoPreview({ url, onAuthExpired }: VideoPreviewProps) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const resumeTimeRef = useRef<number>(0);
  const [buffering, setBuffering] = useState(true);
  const [speed, setSpeed] = useState(1);
  const [pipSupported] = useState(
    () => typeof document !== "undefined" && Boolean(document.pictureInPictureEnabled)
  );

  // Restore seek position after URL renewal, and ALWAYS pause + release media buffer on unmount.
  useEffect(() => {
    const el = videoRef.current;
    return () => {
      if (el) {
        resumeTimeRef.current = el.currentTime || 0;
        el.pause();
        el.removeAttribute("src");
        el.load();
      }
    };
  }, [url]);

  const handleSpeedChange = (next: number) => {
    setSpeed(next);
    if (videoRef.current) videoRef.current.playbackRate = next;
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
    <div className="flex h-full w-full flex-col items-center justify-center p-4 sm:p-6">
      <div className="relative flex w-full max-w-5xl flex-1 items-center justify-center overflow-hidden rounded-xl bg-black shadow-2xl">
        <video
          ref={videoRef}
          src={url}
          controls
          controlsList="nodownload"
          preload="metadata"
          playsInline
          onLoadedMetadata={(e) => {
            setBuffering(false);
            if (resumeTimeRef.current > 0) {
              e.currentTarget.currentTime = resumeTimeRef.current;
              resumeTimeRef.current = 0;
            }
            e.currentTarget.playbackRate = speed;
          }}
          onWaiting={() => setBuffering(true)}
          onCanPlay={() => setBuffering(false)}
          onPlaying={() => setBuffering(false)}
          onError={() => {
            setBuffering(false);
            onAuthExpired?.();
          }}
          className="max-h-[75vh] w-full object-contain outline-none"
        />
        {buffering && (
          <div className="pointer-events-none absolute inset-0 flex items-center justify-center bg-black/30">
            <Loader2 className="h-8 w-8 animate-spin text-[#3FC1C9]" />
          </div>
        )}
      </div>

      <div className="mt-3 inline-flex items-center gap-1.5 rounded-full border border-zinc-700/80 bg-zinc-900/90 px-3 py-1 text-xs text-zinc-300">
        <span className="text-zinc-500">Speed</span>
        {SPEEDS.map((s) => (
          <button
            key={s}
            type="button"
            onClick={() => handleSpeedChange(s)}
            className={`rounded-full px-2 py-0.5 font-mono transition-colors cursor-pointer ${
              speed === s
                ? "bg-[#3FC1C9] text-zinc-950 font-semibold"
                : "text-zinc-300 hover:bg-zinc-800"
            }`}
          >
            {s}×
          </button>
        ))}
        {pipSupported && (
          <>
            <div className="mx-1 h-4 w-px bg-zinc-700" />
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
    </div>
  );
}
