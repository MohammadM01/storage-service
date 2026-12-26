import { Link } from "react-router-dom";
import { HardDrive, UserPlus } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { formatGuestBytes, GUEST_QUOTA_BYTES } from "./guestDb";
import { IS_STANDALONE_DEMO } from "@/lib/runtimeMode";

interface GuestLimitDialogProps {
  open: boolean;
  usedBytes: number;
  requiredBytes?: number;
  onOpenChange: (open: boolean) => void;
}

export function GuestLimitDialog({
  open,
  usedBytes,
  requiredBytes,
  onOpenChange,
}: GuestLimitDialogProps) {
  const available = Math.max(0, GUEST_QUOTA_BYTES - usedBytes);
  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <div className="mx-auto mb-2 flex h-12 w-12 items-center justify-center rounded-2xl border border-brand-coral/30 bg-brand-coral/10">
            <HardDrive className="h-6 w-6 text-brand-coral-deep" />
          </div>
          <DialogTitle className="text-center">
            You&apos;ve reached your demo storage limit.
          </DialogTitle>
          <DialogDescription className="text-center">
            {IS_STANDALONE_DEMO
              ? "Delete or clear existing demo files to free up space in this browser-local demo."
              : "Create an account to request more storage and access your files across devices."}
          </DialogDescription>
        </DialogHeader>

        <div className="rounded-xl border border-border bg-secondary/50 p-3.5 text-xs space-y-1.5">
          <div className="flex items-center justify-between">
            <span className="text-muted-foreground">Used</span>
            <span className="font-mono font-medium text-foreground tabular-nums">
              {formatGuestBytes(usedBytes)} / {formatGuestBytes(GUEST_QUOTA_BYTES)}
            </span>
          </div>
          <div className="flex items-center justify-between">
            <span className="text-muted-foreground">Available</span>
            <span className="font-mono text-foreground tabular-nums">
              {formatGuestBytes(available)}
            </span>
          </div>
          {requiredBytes !== undefined && requiredBytes > 0 && (
            <div className="flex items-center justify-between">
              <span className="text-muted-foreground">Attempted upload</span>
              <span className="font-mono font-medium text-destructive tabular-nums">
                {formatGuestBytes(requiredBytes)}
              </span>
            </div>
          )}
        </div>

        <DialogFooter className="flex-col gap-2 sm:flex-col">
          {IS_STANDALONE_DEMO ? (
            <Button className="w-full" onClick={() => onOpenChange(false)}>
              Manage demo files
            </Button>
          ) : (
            <>
              <Button className="w-full" asChild>
                <Link to="/register">
                  <UserPlus className="mr-1.5 h-4 w-4" />
                  Create account
                </Link>
              </Button>
              <div className="flex w-full gap-2">
                <Button variant="outline" className="flex-1" asChild>
                  <Link to="/login">Sign in</Link>
                </Button>
                <Button variant="ghost" className="flex-1" onClick={() => onOpenChange(false)}>
                  Manage demo files
                </Button>
              </div>
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
