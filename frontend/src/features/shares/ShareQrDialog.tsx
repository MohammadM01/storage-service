import { useEffect, useState } from "react";
import QRCode from "qrcode";
import { Check, Copy, Download, QrCode, ShieldCheck } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";

interface ShareQrDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  shareUrl: string;
  fileName: string;
  passwordProtected?: boolean;
}

/**
 * Generates a local-only QR code (no external QR API, zero data leaves the browser).
 * Passwords are NEVER embedded in the QR payload.
 */
export function ShareQrDialog({
  open,
  onOpenChange,
  shareUrl,
  fileName,
  passwordProtected = false,
}: ShareQrDialogProps) {
  const [dataUrl, setDataUrl] = useState<string | null>(null);
  const [qrError, setQrError] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (!open || !shareUrl) {
      return;
    }
    let cancelled = false;
    QRCode.toDataURL(shareUrl, {
      width: 320,
      margin: 2,
      errorCorrectionLevel: "M",
      color: { dark: "#09090b", light: "#ffffff" },
    })
      .then((url) => {
        if (!cancelled) {
          setDataUrl(url);
          setQrError(null);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setQrError("Could not render QR code for this link.");
        }
      });
    return () => {
      cancelled = true;
    };
  }, [open, shareUrl]);

  const activeDataUrl = open && shareUrl ? dataUrl : null;
  const activeQrError = open && shareUrl ? qrError : null;

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(shareUrl);
      setCopied(true);
      toast.success("Sharing link copied");
      window.setTimeout(() => setCopied(false), 2000);
    } catch {
      toast.error("Could not copy automatically. Copy the link manually.");
    }
  };

  const handleDownloadPng = () => {
    if (!dataUrl) return;
    const safeName = fileName.replace(/[^a-zA-Z0-9._-]+/g, "_").slice(0, 60) || "share";
    const link = document.createElement("a");
    link.href = dataUrl;
    link.download = `obstrix-share-${safeName}.png`;
    document.body.appendChild(link);
    link.click();
    link.remove();
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-sm">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary">
              <QrCode className="h-4 w-4" strokeWidth={1.75} />
            </span>
            Share QR code
          </DialogTitle>
          <DialogDescription className="truncate pt-0.5">{fileName}</DialogDescription>
        </DialogHeader>

        <div className="flex flex-col items-center gap-3 py-2">
          <div className="rounded-xl border border-border bg-white p-3 shadow-sm">
            {activeDataUrl ? (
              <img
                src={activeDataUrl}
                alt={`QR code for sharing ${fileName}`}
                className="h-52 w-52 select-none"
                draggable={false}
              />
            ) : activeQrError ? (
              <div className="flex h-52 w-52 items-center justify-center text-center text-xs text-destructive px-4">
                {activeQrError}
              </div>
            ) : (
              <div className="h-52 w-52 animate-pulse rounded-lg bg-zinc-100" />
            )}
          </div>

          <div className="flex items-start gap-2 rounded-lg border border-border bg-secondary/50 px-3 py-2 text-[11px] leading-relaxed text-muted-foreground w-full">
            <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" />
            <span>
              Generated locally in your browser.
              {passwordProtected
                ? " The share password is never embedded in this QR code — share it separately."
                : " Anyone who scans this code can open the link until it expires or is revoked."}
            </span>
          </div>
        </div>

        <DialogFooter className="flex-row gap-2 sm:justify-between">
          <Button type="button" variant="outline" size="sm" onClick={() => void handleCopy()}>
            {copied ? <Check className="h-3.5 w-3.5 text-primary" /> : <Copy className="h-3.5 w-3.5" />}
            {copied ? "Copied" : "Copy link"}
          </Button>
          <Button
            type="button"
            size="sm"
            onClick={handleDownloadPng}
            disabled={!activeDataUrl}
          >
            <Download className="h-3.5 w-3.5" />
            Download PNG
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
