import { useState, type KeyboardEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  Crown,
  Loader2,
  Mail,
  Trash2,
  UserPlus,
  Users,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { useAuth } from "@/features/auth/AuthContext";
import { toApiClientError } from "@/lib/errors";
import {
  grantPrivateAccess,
  listResourceCollaborators,
  PRIVATE_SHARES_KEY,
  revokePrivateShare,
  updatePrivateSharePermission,
} from "./api";
import type {
  Collaborator,
  PrivateResourceType,
  PrivateSharePermission,
  RecipientOutcome,
} from "./types";

interface ShareWithPeopleTabProps {
  resourceType: PrivateResourceType;
  resourceId: string;
  displayName: string;
  onClose: () => void;
}

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function ShareWithPeopleTab({
  resourceType,
  resourceId,
  displayName,
  onClose,
}: ShareWithPeopleTabProps) {
  const { user } = useAuth();
  const userId = user?.userId ?? "anon";
  const queryClient = useQueryClient();

  const [emailInput, setEmailInput] = useState("");
  const [chips, setChips] = useState<string[]>([]);
  const [permission, setPermission] = useState<PrivateSharePermission>("VIEWER");
  const [editorConfirmed, setEditorConfirmed] = useState(false);
  const [message, setMessage] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [outcomes, setOutcomes] = useState<RecipientOutcome[] | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [busyShareId, setBusyShareId] = useState<string | null>(null);
  const [inheritedWarning, setInheritedWarning] = useState<string | null>(null);
  const [pendingUpgrade, setPendingUpgrade] = useState<{
    collab: Collaborator;
    nextPerm: PrivateSharePermission;
  } | null>(null);

  const collabQueryKey = [...PRIVATE_SHARES_KEY(userId), resourceType, resourceId] as const;

  const { data, isLoading, isError, error } = useQuery({
    queryKey: collabQueryKey,
    queryFn: () => listResourceCollaborators(resourceType, resourceId),
    staleTime: 10_000,
  });

  const addEmailsFromText = (raw: string) => {
    const parts = raw
      .split(/[\s,;]+/)
      .map((s) => s.trim().toLowerCase())
      .filter(Boolean);
    if (parts.length === 0) return;

    const next = [...chips];
    let invalidFound: string | null = null;
    for (const part of parts) {
      if (!EMAIL_RE.test(part)) {
        invalidFound = `Enter a valid email address: "${part}"`;
        continue;
      }
      if (next.length >= 20) {
        invalidFound = "You can add at most 20 email addresses per request.";
        break;
      }
      if (!next.includes(part)) {
        next.push(part);
      }
    }
    setChips(next);
    setEmailInput("");
    setFormError(invalidFound);
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "Enter" || e.key === "," || e.key === "Tab") {
      if (emailInput.trim()) {
        e.preventDefault();
        addEmailsFromText(emailInput);
      }
    } else if (e.key === "Backspace" && !emailInput && chips.length > 0) {
      setChips((prev) => prev.slice(0, -1));
    }
  };

  const handleShare = async () => {
    setFormError(null);
    setOutcomes(null);
    setInheritedWarning(null);

    const pending = emailInput.trim()
      ? [...chips, ...emailInput.split(/[\s,;]+/).map((s) => s.trim().toLowerCase()).filter(Boolean)]
      : chips;
    const unique = Array.from(new Set(pending));
    if (unique.length === 0) {
      setFormError("Add at least one recipient email address.");
      return;
    }
    const invalid = unique.find((e) => !EMAIL_RE.test(e));
    if (invalid) {
      setFormError(`Enter a valid email address: "${invalid}"`);
      return;
    }
    if (unique.length > 20) {
      setFormError("You can share with at most 20 recipients per request.");
      return;
    }

    if (permission === "EDITOR" && !editorConfirmed) {
      setFormError("Confirm that you understand Editors can add files and use your available storage.");
      return;
    }

    setSubmitting(true);
    try {
      const res = await grantPrivateAccess({
        resourceType,
        resourceId,
        emails: unique,
        permission,
        message: message.trim() ? message.trim() : undefined,
      });
      setChips([]);
      setEmailInput("");
      setMessage("");
      setEditorConfirmed(false);
      setOutcomes(res.results);
      toast.success("Sharing request processed");
      await queryClient.invalidateQueries({ queryKey: collabQueryKey });
    } catch (err) {
      setFormError(toApiClientError(err).message);
    } finally {
      setSubmitting(false);
    }
  };

  const executeChangePermission = async (collab: Collaborator, nextPerm: PrivateSharePermission) => {
    setBusyShareId(collab.shareId);
    setInheritedWarning(null);
    try {
      const updated = await updatePrivateSharePermission(collab.shareId, nextPerm);
      if (
        updated.source === "DIRECT_AND_INHERITED" &&
        updated.inheritedPermission &&
        ((updated.inheritedPermission === "EDITOR" && nextPerm !== "EDITOR") ||
          (updated.inheritedPermission === "DOWNLOADER" && nextPerm === "VIEWER"))
      ) {
        setInheritedWarning(
          `${collab.email} still has ${updated.inheritedPermission} access inherited from a parent folder.`
        );
      }
      toast.success(`Updated access for ${collab.email}`);
      await queryClient.invalidateQueries({ queryKey: collabQueryKey });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusyShareId(null);
    }
  };

  const handleChangePermission = async (collab: Collaborator, nextPerm: PrivateSharePermission) => {
    if (collab.permission === nextPerm) return;
    if (nextPerm === "EDITOR") {
      setPendingUpgrade({ collab, nextPerm });
      return;
    }
    await executeChangePermission(collab, nextPerm);
  };

  const handleRevoke = async (collab: Collaborator) => {
    setBusyShareId(collab.shareId);
    setInheritedWarning(null);
    try {
      const res = await revokePrivateShare(collab.shareId);
      if (res.stillHasInheritedAccess) {
        setInheritedWarning(
          `Direct access for ${collab.email} was removed, but they still have inherited ${res.inheritedPermission ?? "VIEWER"} access from a parent folder.`
        );
      }
      toast.success(`Removed direct access for ${collab.email}`);
      await queryClient.invalidateQueries({ queryKey: collabQueryKey });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusyShareId(null);
    }
  };

  return (
    <div className="space-y-4">
      <div className="space-y-2.5 rounded-xl border border-border bg-secondary/25 p-3.5">
        <div className="flex items-center justify-between gap-2">
          <label htmlFor="collab-email-input" className="text-xs font-medium text-foreground">
            Invite registered OBSTRIX users by email
          </label>
          <span className="text-[11px] text-muted-foreground">Exact email match</span>
        </div>

        <div className="flex min-h-10 flex-wrap items-center gap-1.5 rounded-lg border border-input bg-background px-2.5 py-1.5 focus-within:ring-2 focus-within:ring-ring">
          {chips.map((chip) => (
            <span
              key={chip}
              className="inline-flex items-center gap-1 rounded-md border border-border bg-secondary px-2 py-0.5 text-xs text-foreground"
            >
              <Mail className="h-3 w-3 text-muted-foreground" />
              {chip}
              <button
                type="button"
                onClick={() => setChips((prev) => prev.filter((c) => c !== chip))}
                aria-label={`Remove ${chip}`}
                className="ml-0.5 rounded p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
              >
                <X className="h-3 w-3" />
              </button>
            </span>
          ))}
          <input
            id="collab-email-input"
            type="email"
            value={emailInput}
            onChange={(e) => setEmailInput(e.target.value)}
            onKeyDown={handleKeyDown}
            onBlur={() => {
              if (emailInput.trim()) addEmailsFromText(emailInput);
            }}
            placeholder={chips.length === 0 ? "colleague@company.com" : "Add another email…"}
            className="min-w-[160px] flex-1 bg-transparent py-1 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none"
          />
        </div>

        <div className="space-y-2">
          <select
            aria-label="Permission level"
            value={permission}
            onChange={(e) => {
              const next = e.target.value as PrivateSharePermission;
              setPermission(next);
              if (next !== "EDITOR") setEditorConfirmed(false);
            }}
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs font-medium text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          >
            <option value="VIEWER">Viewer — view &amp; preview only</option>
            <option value="DOWNLOADER">Downloader — view, preview &amp; download</option>
            <option value="EDITOR">Editor — upload, create folders, rename &amp; update versions</option>
          </select>
          <input
            type="text"
            maxLength={280}
            value={message}
            onChange={(e) => setMessage(e.target.value)}
            placeholder="Optional note (max 280 chars)"
            aria-label="Optional share message"
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          />
        </div>

        {permission === "EDITOR" && (
          <label className="flex items-start gap-2 rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11px] text-amber-900 dark:text-amber-200 cursor-pointer">
            <input
              type="checkbox"
              checked={editorConfirmed}
              onChange={(e) => setEditorConfirmed(e.target.checked)}
              className="mt-0.5 h-3.5 w-3.5 rounded border-amber-500 accent-amber-600"
            />
            <span>
              <strong>Editors can add files and use your available storage.</strong> They cannot
              delete items, move items, reshare, manage collaborators, or rename the shared root
              folder.
            </span>
          </label>
        )}

        <p className="text-[11px] leading-relaxed text-muted-foreground">
          {resourceType === "FOLDER"
            ? "Recipients gain access to this folder and items inside it. "
            : ""}
          Viewers can inspect metadata and preview supported files in the browser (browser-rendered
          content cannot be guaranteed impossible to copy).
        </p>

        {formError && (
          <div
            role="alert"
            className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
          >
            {formError}
          </div>
        )}

        {outcomes && (
          <div className="space-y-1 rounded-lg border border-border bg-background/70 px-3 py-2 text-[11px]">
            {outcomes.map((o) => (
              <div key={o.email} className="flex items-start justify-between gap-2">
                <span className="font-mono text-foreground">{o.email}</span>
                <span
                  className={
                    o.status === "PROCESSED"
                      ? "text-right text-muted-foreground"
                      : "text-right text-amber-600 dark:text-amber-300"
                  }
                >
                  {o.message}
                </span>
              </div>
            ))}
          </div>
        )}

        <div className="flex justify-end">
          <Button
            type="button"
            size="sm"
            onClick={() => void handleShare()}
            disabled={submitting}
          >
            {submitting ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <UserPlus className="h-3.5 w-3.5" />}
            {submitting ? "Sharing…" : `Share ${resourceType === "FOLDER" ? "folder" : "file"}`}
          </Button>
        </div>
      </div>

      {inheritedWarning && (
        <div
          role="status"
          className="flex items-start gap-2 rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200"
        >
          <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
          <span>{inheritedWarning}</span>
        </div>
      )}

      <div className="space-y-2">
        <div className="flex items-center gap-2 text-xs font-medium text-foreground">
          <Users className="h-3.5 w-3.5 text-muted-foreground" />
          <span>People with access to &ldquo;{displayName}&rdquo;</span>
        </div>

        <div className="max-h-56 space-y-1.5 overflow-y-auto rounded-xl border border-border p-2">
          {/* Owner row */}
          <div className="flex items-center justify-between gap-2 rounded-lg bg-secondary/40 px-2.5 py-2">
            <div className="min-w-0">
              <p className="truncate text-xs font-medium text-foreground">
                {data?.ownerEmail ?? user?.email ?? "You"}
              </p>
              <p className="text-[11px] text-muted-foreground">Owner</p>
            </div>
            <Badge variant="secondary" className="gap-1 text-[10px]">
              <Crown className="h-3 w-3" />
              Owner
            </Badge>
          </div>

          {isLoading ? (
            <div className="flex items-center justify-center py-6 text-xs text-muted-foreground">
              <Loader2 className="mr-2 h-3.5 w-3.5 animate-spin" />
              Loading collaborators…
            </div>
          ) : isError ? (
            <p className="px-2 py-3 text-xs text-destructive">
              {toApiClientError(error).message}
            </p>
          ) : data && data.collaborators.length === 0 ? (
            <p className="px-2 py-3 text-xs text-muted-foreground">
              {data.hasInheritedFolderShares
                ? "No direct collaborators yet. Some users have access inherited from a parent folder."
                : "Not shared directly with any other OBSTRIX users yet."}
            </p>
          ) : (
            data?.collaborators.map((collab) => {
              const busy = busyShareId === collab.shareId;
              return (
                <div
                  key={collab.shareId}
                  className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border/60 px-2.5 py-2"
                >
                  <div className="min-w-0 flex-1">
                    <p className="truncate text-xs font-medium text-foreground">{collab.email}</p>
                    <div className="mt-0.5 flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
                      <span>Direct</span>
                      {collab.source === "DIRECT_AND_INHERITED" && (
                        <Badge variant="outline" className="text-[10px] py-0 px-1.5">
                          + Inherited ({collab.inheritedPermission})
                        </Badge>
                      )}
                    </div>
                  </div>
                  <div className="flex items-center gap-1.5">
                    <select
                      aria-label={`Permission for ${collab.email}`}
                      value={collab.permission}
                      disabled={busy}
                      onChange={(e) =>
                        void handleChangePermission(
                          collab,
                          e.target.value as PrivateSharePermission
                        )
                      }
                      className="h-8 min-w-[126px] rounded-md border border-input bg-background px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                    >
                      <option value="VIEWER">Viewer</option>
                      <option value="DOWNLOADER">Downloader</option>
                      <option value="EDITOR">Editor</option>
                    </select>
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-sm"
                      disabled={busy}
                      aria-label={`Remove ${collab.email}`}
                      title="Remove direct access"
                      onClick={() => void handleRevoke(collab)}
                      className="h-8 w-8 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
                    >
                      {busy ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin" />
                      ) : (
                        <Trash2 className="h-3.5 w-3.5" />
                      )}
                    </Button>
                  </div>
                </div>
              );
            })
          )}
        </div>
      </div>

      {pendingUpgrade && (
        <div
          role="alertdialog"
          aria-label="Confirm Editor permission"
          className="space-y-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-950 dark:text-amber-100"
        >
          <div className="flex items-start gap-2">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-amber-600 dark:text-amber-300" />
            <p>
              Grant <strong>Editor</strong> access to <strong>{pendingUpgrade.collab.email}</strong>?
              Editors can add files and use your available storage.
            </p>
          </div>
          <div className="flex justify-end gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setPendingUpgrade(null)}
            >
              Cancel
            </Button>
            <Button
              type="button"
              size="sm"
              onClick={() => {
                const target = pendingUpgrade;
                setPendingUpgrade(null);
                void executeChangePermission(target.collab, target.nextPerm);
              }}
            >
              Confirm Editor access
            </Button>
          </div>
        </div>
      )}

      <div className="flex justify-end border-t border-border pt-3">
        <Button type="button" variant="outline" size="sm" onClick={onClose}>
          Done
        </Button>
      </div>
    </div>
  );
}
