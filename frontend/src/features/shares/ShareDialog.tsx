import { useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Check, Copy, Link2, Loader2, ShieldAlert } from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import { createShareLink, SHARES_QUERY_KEY } from "./api";
import type { CreateShareResult, ShareExpiryOption } from "./types";

const EXPIRY_OPTIONS: { value: ShareExpiryOption; label: string; hint: string }[] = [
  { value: "1h", label: "1 hour", hint: "Short-lived transfer" },
  { value: "24h", label: "24 hours", hint: "Recommended" },
  { value: "7d", label: "7 days", hint: "Maximum duration" },
];

export interface ShareTarget {
  fileId: string;
  displayName: string;
  versionId?: string;
  versionNumber?: number;
}

interface ShareDialogProps {
  target: ShareTarget | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

export function ShareDialog({ target, open, onOpenChange }: ShareDialogProps) {
  const queryClient = useQueryClient();
  const [expiresIn, setExpiresIn] = useState<ShareExpiryOption>("24h");
  const [creating, setCreating] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [created, setCreated] = useState<CreateShareResult | null>(null);
  const [copied, setCopied] = useState(false);

  const handleClose = (nextOpen: boolean) => {
    if (creating) return;
    if (!nextOpen) {
      // Clear the one-time raw URL from React state on close so it cannot linger in memory.
      setCreated(null);
      setErrorMessage(null);
      setCopied(false);
      setExpiresIn("24h");
    }
    onOpenChange(nextOpen);
  };

  const handleGenerate = async () => {
    if (!target) return;
    setCreating(true);
    setErrorMessage(null);
    try {
      const result = await createShareLink({
        fileId: target.fileId,
        versionId: target.versionId,
        expiresIn,
      });
      setCreated(result);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      setErrorMessage(toApiClientError(err).message);
    } finally {
      setCreating(false);
    }
  };

  const handleCopy = async () => {
    if (!created) return;
    try {
      await navigator.clipboard.writeText(created.shareUrl);
      setCopied(true);
      toast.success("Sharing link copied to clipboard");
      window.setTimeout(() => setCopied(false), 2000);
    } catch {
      toast.error("Could not copy automatically. Select and copy the link manually.");
    }
  };

  return (
    <Dialog open={open} onOpenChange={handleClose}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-primary/10 text-primary">
              <Link2 className="h-4 w-4" strokeWidth={1.75} />
            </span>
            {created ? "Share link created" : "Create secure share link"}
          </DialogTitle>
          <DialogDescription className="pt-1 leading-relaxed">
            {target ? (
              <>
                Share <span className="font-medium text-foreground">{target.displayName}</span>
                {target.versionNumber !== undefined ? (
                  <>
                    {" "}
                    pinned to <Badge variant="secondary" className="mx-0.5 align-middle">v{target.versionNumber}</Badge>
                  </>
                ) : (
                  " pinned to its current version"
                )}
                .
              </>
            ) : (
              "Generate a revocable download link."
            )}
          </DialogDescription>
        </DialogHeader>

        {!created ? (
          <div className="space-y-4">
            <fieldset className="space-y-2">
              <legend className="text-xs font-medium text-foreground">Link expiration</legend>
              <div className="grid grid-cols-3 gap-2">
                {EXPIRY_OPTIONS.map((opt) => (
                  <label
                    key={opt.value}
                    className={cn(
                      "flex cursor-pointer flex-col rounded-lg border px-3 py-2.5 text-left transition-colors has-[:focus-visible]:ring-2 has-[:focus-visible]:ring-ring has-[:focus-visible]:ring-offset-1 has-[:focus-visible]:ring-offset-card",
                      expiresIn === opt.value
                        ? "border-primary bg-accent/50"
                        : "border-border hover:bg-secondary/60"
                    )}
                  >
                    <span className="flex items-center gap-2 text-xs font-medium text-foreground">
                      <input
                        type="radio"
                        name="shareExpiry"
                        checked={expiresIn === opt.value}
                        onChange={() => setExpiresIn(opt.value)}
                        className="accent-primary focus:outline-none focus-visible:outline-none"
                      />
                      {opt.label}
                    </span>
                    <span className="mt-0.5 pl-5 text-[11px] text-muted-foreground">
                      {opt.hint}
                    </span>
                  </label>
                ))}
              </div>
            </fieldset>

            <div className="rounded-lg border border-border bg-secondary/50 px-3.5 py-2.5 text-xs text-muted-foreground leading-relaxed">
              Links stay pinned to the exact version at creation time. Only a SHA-256 hash of the
              token is stored in PostgreSQL, so the raw link is displayed once and can be revoked
              anytime from Sharing Links.
            </div>

            {errorMessage && (
              <div
                role="alert"
                className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-xs text-destructive"
              >
                {errorMessage}
              </div>
            )}

            <DialogFooter>
              <Button variant="outline" onClick={() => handleClose(false)} disabled={creating}>
                Cancel
              </Button>
              <Button onClick={() => void handleGenerate()} disabled={creating}>
                {creating && <Loader2 className="h-4 w-4 animate-spin" />}
                {creating ? "Generating…" : "Generate secure link"}
              </Button>
            </DialogFooter>
          </div>
        ) : (
          <div className="space-y-4">
            <div className="flex items-start gap-2.5 rounded-lg border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200 leading-relaxed">
              <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5" strokeWidth={1.75} />
              <span>
                Copy this link now. For your security, OBSTRIX stores only its cryptographic hash
                and cannot display this URL again after you close this dialog.
              </span>
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center justify-between text-xs text-muted-foreground">
                <span>One-time download link (v{created.versionNumber})</span>
                <span>Expires {formatDateTime(created.expiresAt)}</span>
              </div>
              <div className="flex items-center gap-2">
                <input
                  type="text"
                  readOnly
                  value={created.shareUrl}
                  aria-label="Generated sharing link"
                  onFocus={(e) => e.currentTarget.select()}
                  className="h-9 flex-1 rounded-lg border border-input bg-secondary/40 px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                />
                <Button type="button" variant="outline" size="sm" onClick={() => void handleCopy()}>
                  {copied ? (
                    <>
                      <Check className="h-3.5 w-3.5 text-primary" />
                      Copied
                    </>
                  ) : (
                    <>
                      <Copy className="h-3.5 w-3.5" />
                      Copy
                    </>
                  )}
                </Button>
              </div>
            </div>

            <DialogFooter>
              <Button onClick={() => handleClose(false)}>Done</Button>
            </DialogFooter>
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
