import { useState, type FormEvent } from "react";
import { Loader2, Pencil } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { getFileExtension } from "@/lib/format";

interface RenameFileDialogProps {
  currentName: string | null;
  open: boolean;
  saving: boolean;
  errorMessage: string | null;
  onOpenChange: (open: boolean) => void;
  onSubmit: (nextName: string) => void;
}

export function RenameFileDialog({
  currentName,
  open,
  saving,
  errorMessage,
  onOpenChange,
  onSubmit,
}: RenameFileDialogProps) {
  const [value, setValue] = useState(currentName ?? "");
  const [prevName, setPrevName] = useState(currentName);

  if (currentName !== prevName) {
    setPrevName(currentName);
    setValue(currentName ?? "");
  }

  const ext = currentName ? getFileExtension(currentName) : "";

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    const trimmed = value.trim();
    if (!trimmed) return;
    onSubmit(trimmed);
  };

  return (
    <Dialog open={open} onOpenChange={(next) => (!saving ? onOpenChange(next) : undefined)}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Pencil className="h-4 w-4 text-primary" strokeWidth={1.75} />
            Rename file
          </DialogTitle>
          <DialogDescription>
            Stored object keys stay immutable; renaming updates metadata only.
            {ext ? ` Keep the .${ext} extension.` : ""}
          </DialogDescription>
        </DialogHeader>

        <form onSubmit={handleSubmit} className="space-y-4">
          {errorMessage && (
            <div
              role="alert"
              className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
            >
              {errorMessage}
            </div>
          )}

          <div className="space-y-1.5">
            <Label htmlFor="rename-file-input">Display name</Label>
            <Input
              id="rename-file-input"
              value={value}
              onChange={(e) => setValue(e.target.value)}
              disabled={saving}
              autoFocus
              required
            />
          </div>

          <DialogFooter>
            <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={saving}>
              Cancel
            </Button>
            <Button type="submit" disabled={saving || value.trim().length === 0}>
              {saving && <Loader2 className="h-4 w-4 animate-spin" />}
              {saving ? "Renaming…" : "Save name"}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}
