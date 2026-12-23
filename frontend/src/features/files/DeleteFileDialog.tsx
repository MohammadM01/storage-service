import { Loader2, Trash2 } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";

interface DeleteFileDialogProps {
  filename: string | null;
  open: boolean;
  deleting: boolean;
  onOpenChange: (open: boolean) => void;
  onConfirm: () => void;
}

export function DeleteFileDialog({
  filename,
  open,
  deleting,
  onOpenChange,
  onConfirm,
}: DeleteFileDialogProps) {
  return (
    <Dialog open={open} onOpenChange={(next) => (!deleting ? onOpenChange(next) : undefined)}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-destructive/10 text-destructive">
              <Trash2 className="h-4 w-4" strokeWidth={1.75} />
            </span>
            Move file to Recycle Bin?
          </DialogTitle>
          <DialogDescription className="pt-1.5 leading-relaxed">
            <span className="font-medium text-foreground">{filename}</span> will be hidden from My Files
            and retained in your Recycle Bin for 7 days before scheduled purge.
          </DialogDescription>
        </DialogHeader>

        <div className="rounded-lg border border-border bg-secondary/50 px-3.5 py-2.5 text-xs text-muted-foreground leading-relaxed">
          Storage quota stays charged while the file is in the Recycle Bin. Quota is released only after
          permanent deletion confirms physical removal from object storage.
        </div>

        <DialogFooter>
          <Button variant="outline" onClick={() => onOpenChange(false)} disabled={deleting}>
            Cancel
          </Button>
          <Button variant="destructive" onClick={onConfirm} disabled={deleting}>
            {deleting && <Loader2 className="h-4 w-4 animate-spin" />}
            {deleting ? "Moving…" : "Move to Recycle Bin"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
