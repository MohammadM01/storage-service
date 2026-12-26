import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Ban,
  Check,
  ChevronLeft,
  ChevronRight,
  Copy,
  Eye,
  EyeOff,
  Loader2,
  Lock,
  QrCode,
  RefreshCw,
  Search,
  Settings2,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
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
import { Skeleton } from "@/components/ui/skeleton";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime, formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  listShareLinks,
  regenerateShareLink,
  revokeShareLink,
  SHARES_QUERY_KEY,
  updateShareLink,
} from "./api";
import { ShareQrDialog } from "./ShareQrDialog";
import {
  ACCESS_MODE_LABELS,
  EXPIRY_PRESET_LABELS,
  type CreateShareResult,
  type ShareAccessMode,
  type ShareExpiryPreset,
  type ShareLinkItem,
  type ShareLinkStatus,
  type ShareSortOption,
  type ShareStatusFilter,
} from "./types";

const PAGE_SIZE = 20;

const STATUS_BADGE: Record<
  ShareLinkStatus,
  { label: string; variant: "success" | "secondary" | "warning" | "destructive" }
> = {
  ACTIVE: { label: "Active", variant: "success" },
  EXPIRED: { label: "Expired", variant: "secondary" },
  EXHAUSTED: { label: "Limit reached", variant: "warning" },
  REVOKED: { label: "Revoked", variant: "destructive" },
};

const STATUS_TABS: { value: ShareStatusFilter; label: string; countKey: "all" | "active" | "expired" | "exhausted" | "revoked" }[] = [
  { value: "ALL", label: "All", countKey: "all" },
  { value: "ACTIVE", label: "Active", countKey: "active" },
  { value: "EXPIRED", label: "Expired", countKey: "expired" },
  { value: "EXHAUSTED", label: "Limit reached", countKey: "exhausted" },
  { value: "REVOKED", label: "Revoked", countKey: "revoked" },
];

export function SharesPage() {
  const queryClient = useQueryClient();
  const [page, setPage] = useState(1);
  const [statusFilter, setStatusFilter] = useState<ShareStatusFilter>("ALL");
  const [searchInput, setSearchInput] = useState("");
  const [sortBy, setSortBy] = useState<ShareSortOption>("NEWEST");

  const [revokeTarget, setRevokeTarget] = useState<ShareLinkItem | null>(null);
  const [revoking, setRevoking] = useState(false);

  const [editTarget, setEditTarget] = useState<ShareLinkItem | null>(null);
  const [editAccessMode, setEditAccessMode] = useState<ShareAccessMode>("PREVIEW_AND_DOWNLOAD");
  const [editExpiryPreset, setEditExpiryPreset] = useState<"" | ShareExpiryPreset>("");
  const [editUnlimited, setEditUnlimited] = useState(true);
  const [editMaxDownloads, setEditMaxDownloads] = useState("5");
  const [editPasswordAction, setEditPasswordAction] = useState<"keep" | "set" | "remove">("keep");
  const [editNewPassword, setEditNewPassword] = useState("");
  const [editConfirmPassword, setEditConfirmPassword] = useState("");
  const [editShowPw, setEditShowPw] = useState(false);
  const [editError, setEditError] = useState<string | null>(null);
  const [savingEdit, setSavingEdit] = useState(false);

  const [regenTarget, setRegenTarget] = useState<ShareLinkItem | null>(null);
  const [regenerating, setRegenerating] = useState(false);
  const [regeneratedResult, setRegeneratedResult] = useState<CreateShareResult | null>(null);
  const [copiedRegen, setCopiedRegen] = useState(false);
  const [qrOpen, setQrOpen] = useState(false);

  const { data, isLoading, isFetching, isError, error, refetch } = useQuery({
    queryKey: [...SHARES_QUERY_KEY, { page, size: PAGE_SIZE, statusFilter, searchInput, sortBy }],
    queryFn: () =>
      listShareLinks({
        page,
        size: PAGE_SIZE,
        status: statusFilter,
        q: searchInput,
        sort: sortBy,
      }),
    placeholderData: (prev) => prev,
  });

  const openEditDialog = (link: ShareLinkItem) => {
    setEditTarget(link);
    setEditAccessMode(link.accessMode);
    setEditExpiryPreset("");
    setEditUnlimited(link.maxDownloads === null);
    setEditMaxDownloads(link.maxDownloads !== null ? String(link.maxDownloads) : "5");
    setEditPasswordAction("keep");
    setEditNewPassword("");
    setEditConfirmPassword("");
    setEditShowPw(false);
    setEditError(null);
  };

  const handleSaveEdit = async () => {
    if (!editTarget) return;
    setEditError(null);

    let maxDownloads: number | null = null;
    if (!editUnlimited) {
      const parsed = Number.parseInt(editMaxDownloads, 10);
      if (!Number.isFinite(parsed) || parsed < 1 || parsed > 1_000_000) {
        setEditError("Enter a valid download limit between 1 and 1,000,000.");
        return;
      }
      if (parsed < editTarget.downloadsConsumed) {
        setEditError(`Cannot set limit below already consumed downloads (${editTarget.downloadsConsumed}).`);
        return;
      }
      maxDownloads = parsed;
    }

    if (editPasswordAction === "set") {
      if (editNewPassword.length < 8) {
        setEditError("New password must be at least 8 characters.");
        return;
      }
      if (editNewPassword !== editConfirmPassword) {
        setEditError("Passwords do not match.");
        return;
      }
    }

    setSavingEdit(true);
    try {
      await updateShareLink(editTarget.shareLinkId, {
        accessMode: editAccessMode,
        expiresIn: editExpiryPreset || undefined,
        updateMaxDownloads: true,
        maxDownloads,
        newPassword: editPasswordAction === "set" ? editNewPassword : undefined,
        confirmPassword: editPasswordAction === "set" ? editConfirmPassword : undefined,
        removePassword: editPasswordAction === "remove",
      });
      toast.success("Share link settings updated");
      setEditTarget(null);
      setEditNewPassword("");
      setEditConfirmPassword("");
      await queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY });
    } catch (err) {
      setEditError(toApiClientError(err).message);
    } finally {
      setSavingEdit(false);
    }
  };

  const handleConfirmRegenerate = async () => {
    if (!regenTarget) return;
    setRegenerating(true);
    try {
      const result = await regenerateShareLink(regenTarget.shareLinkId);
      setRegeneratedResult(result);
      setRegenTarget(null);
      await queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY });
      toast.success("New share link generated. Previous URL is now invalid.");
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setRegenerating(false);
    }
  };

  const handleConfirmRevoke = async () => {
    if (!revokeTarget) return;
    setRevoking(true);
    try {
      await revokeShareLink(revokeTarget.shareLinkId);
      toast.success(
        `Revoked sharing link for "${revokeTarget.displayName}" (v${revokeTarget.versionNumber})`
      );
      setRevokeTarget(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setRevoking(false);
    }
  };

  const items = data?.items ?? [];
  const totalItems = data?.totalItems ?? 0;
  const totalPages = data?.totalPages ?? 0;
  const counts = data?.counts ?? { all: 0, active: 0, expired: 0, exhausted: 0, revoked: 0 };

  return (
    <div className="space-y-5">
      <div>
        <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">
          Sharing Links
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          {isLoading
            ? "Loading sharing links… "
            : `${counts.all.toLocaleString()} total link${counts.all === 1 ? "" : "s"} (${counts.active.toLocaleString()} active). `}
          Only token hashes are stored; regenerate a link anytime to get a fresh URL and QR code.
        </p>
      </div>

      {/* Status tabs & search/sort toolbar */}
      <div className="flex flex-col gap-3 lg:flex-row lg:items-center lg:justify-between">
        <div className="flex flex-wrap gap-1 rounded-xl border border-border bg-secondary/30 p-1">
          {STATUS_TABS.map((tab) => {
            const active = statusFilter === tab.value;
            return (
              <button
                key={tab.value}
                type="button"
                onClick={() => {
                  setStatusFilter(tab.value);
                  setPage(1);
                }}
                className={cn(
                  "flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-medium transition-colors",
                  active
                    ? "bg-background text-foreground shadow-sm"
                    : "text-muted-foreground hover:text-foreground"
                )}
              >
                <span>{tab.label}</span>
                <span
                  className={cn(
                    "font-mono text-[10px] tabular-nums",
                    active ? "text-primary" : "text-muted-foreground/80"
                  )}
                >
                  {counts[tab.countKey]}
                </span>
              </button>
            );
          })}
        </div>

        <div className="flex items-center gap-2">
          <div className="relative flex-1 sm:w-56">
            <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground" />
            <input
              type="search"
              value={searchInput}
              onChange={(e) => {
                setSearchInput(e.target.value);
                setPage(1);
              }}
              placeholder="Filter by file name…"
              aria-label="Filter sharing links by file name"
              className="h-9 w-full rounded-lg border border-input bg-background pl-8 pr-3 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
            />
          </div>
          <select
            value={sortBy}
            onChange={(e) => {
              setSortBy(e.target.value as ShareSortOption);
              setPage(1);
            }}
            aria-label="Sort sharing links"
            className="h-9 rounded-lg border border-input bg-background px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          >
            <option value="NEWEST">Newest</option>
            <option value="OLDEST">Oldest</option>
            <option value="EXPIRING_SOON">Expiring soon</option>
            <option value="MOST_DOWNLOADED">Most downloaded</option>
            <option value="MOST_VIEWED">Most viewed</option>
            <option value="NAME_ASC">Name A–Z</option>
          </select>
        </div>
      </div>

      {isError && (
        <div
          role="alert"
          className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center"
        >
          <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
            Try again
          </Button>
        </div>
      )}

      {isLoading && (
        <div className="overflow-hidden rounded-xl border border-border bg-card divide-y divide-border">
          {Array.from({ length: 4 }).map((_, i) => (
            <div key={i} className="flex items-center justify-between gap-4 px-5 py-3.5">
              <Skeleton className="h-4 w-56" />
              <Skeleton className="h-5 w-24" />
            </div>
          ))}
        </div>
      )}

      {!isLoading && !isError && items.length === 0 && (
        <EmptyState
          variant="shares"
          title={statusFilter === "ALL" && !searchInput ? "No sharing links yet" : "No matching links"}
          description={
            statusFilter === "ALL" && !searchInput
              ? "Open any file's menu or version history in My Files to generate an expiring, revocable link."
              : "Try switching status filters or clearing your search query."
          }
        />
      )}

      {!isLoading && !isError && items.length > 0 && (
        <div
          className={cn(
            "overflow-hidden rounded-xl border border-border bg-card transition-opacity",
            isFetching && "opacity-75"
          )}
        >
          {/* Mobile/tablet stacked cards (zero horizontal scroll below 1280px) */}
          <div className="divide-y divide-border xl:hidden">
            {items.map((link) => {
              const statusMeta = STATUS_BADGE[link.status] ?? {
                label: link.status,
                variant: "secondary" as const,
              };
              const canManage = link.status === "ACTIVE" || link.status === "EXHAUSTED";
              return (
                <div key={`m-${link.shareLinkId}`} className="p-4 space-y-2.5 text-xs">
                  <div className="flex items-start justify-between gap-2">
                    <div className="min-w-0 flex-1">
                      <p className="break-words text-[13.5px] font-medium text-foreground">
                        {link.displayName}
                      </p>
                      <div className="mt-1 flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
                        <Badge variant="outline" className="font-mono text-[10px] py-0">
                          v{link.versionNumber}
                        </Badge>
                        <span>{ACCESS_MODE_LABELS[link.accessMode]}</span>
                        <span>·</span>
                        <span>{formatBytes(link.sizeBytes)}</span>
                        {link.passwordProtected && (
                          <span className="inline-flex items-center gap-0.5 text-primary">
                            <Lock className="h-3 w-3" />
                            Protected
                          </span>
                        )}
                      </div>
                    </div>
                    <Badge variant={statusMeta.variant} className="shrink-0">{statusMeta.label}</Badge>
                  </div>
                  <div className="flex flex-wrap gap-x-4 gap-y-1 text-[11px] text-muted-foreground tabular-nums">
                    <span>
                      Downloads: <strong className="font-mono text-foreground">{link.downloadsConsumed.toLocaleString()}</strong>
                      {" / "}
                      {link.maxDownloads !== null ? link.maxDownloads.toLocaleString() : "∞"}
                    </span>
                    <span>Views: <strong className="font-mono text-foreground">{link.viewCount.toLocaleString()}</strong></span>
                    <span>
                      {link.status === "REVOKED" && link.revokedAt
                        ? `Revoked ${formatRelativeDate(link.revokedAt)}`
                        : `Expires ${formatRelativeDate(link.expiresAt)}`}
                    </span>
                  </div>
                  {canManage && (
                    <div className="flex flex-wrap items-center gap-2 pt-0.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-9 px-3 text-xs"
                        onClick={() => openEditDialog(link)}
                      >
                        <Settings2 className="h-3.5 w-3.5" />
                        Edit
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-9 px-3 text-xs"
                        onClick={() => setRegenTarget(link)}
                      >
                        <RefreshCw className="h-3.5 w-3.5" />
                        Regenerate
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-9 px-3 text-xs text-destructive hover:bg-destructive/10 hover:text-destructive"
                        onClick={() => setRevokeTarget(link)}
                      >
                        <Ban className="h-3.5 w-3.5" strokeWidth={1.75} />
                        Revoke
                      </Button>
                    </div>
                  )}
                </div>
              );
            })}
          </div>
          <div className="hidden xl:block overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-4 py-2.5">File &amp; access</th>
                  <th className="px-4 py-2.5 w-28">Status</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-36">Downloads</th>
                  <th className="hidden lg:table-cell px-4 py-2.5 w-24 text-right">Views</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-36">Expires</th>
                  <th className="px-4 py-2.5 w-44 text-right">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((link) => {
                  const statusMeta = STATUS_BADGE[link.status] ?? {
                    label: link.status,
                    variant: "secondary" as const,
                  };
                  const canManage = link.status === "ACTIVE" || link.status === "EXHAUSTED";
                  const progressPct =
                    link.maxDownloads && link.maxDownloads > 0
                      ? Math.min(100, Math.round((link.downloadsConsumed / link.maxDownloads) * 100))
                      : 0;
                  return (
                    <tr key={link.shareLinkId} className="hover:bg-secondary/40 transition-colors">
                      <td className="px-4 py-3 max-w-xs">
                        <p className="truncate text-[13px] font-medium text-foreground" title={link.displayName}>
                          {link.displayName}
                        </p>
                        <div className="mt-1 flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
                          <Badge variant="outline" className="font-mono text-[10px] py-0">
                            v{link.versionNumber}
                          </Badge>
                          <span>{ACCESS_MODE_LABELS[link.accessMode]}</span>
                          <span>·</span>
                          <span>{formatBytes(link.sizeBytes)}</span>
                          {link.passwordProtected && (
                            <span
                              className="inline-flex items-center gap-0.5 text-primary"
                              title="Password protected"
                            >
                              <Lock className="h-3 w-3" />
                              Protected
                            </span>
                          )}
                        </div>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <Badge variant={statusMeta.variant}>{statusMeta.label}</Badge>
                      </td>
                      <td className="hidden md:table-cell px-4 py-3 whitespace-nowrap">
                        <div className="text-xs font-mono tabular-nums text-foreground">
                          {link.downloadsConsumed.toLocaleString()}
                          <span className="text-muted-foreground">
                            {" / "}
                            {link.maxDownloads !== null ? link.maxDownloads.toLocaleString() : "∞"}
                          </span>
                        </div>
                        {link.maxDownloads !== null && (
                          <div className="mt-1 h-1.5 w-24 overflow-hidden rounded-full bg-secondary">
                            <div
                              className={cn(
                                "h-full rounded-full transition-all",
                                progressPct >= 100 ? "bg-amber-500" : "bg-primary"
                              )}
                              style={{ width: `${progressPct}%` }}
                            />
                          </div>
                        )}
                      </td>
                      <td
                        className="hidden lg:table-cell px-4 py-3 text-xs font-mono text-muted-foreground tabular-nums text-right whitespace-nowrap"
                        title={
                          link.lastAccessedAt
                            ? `Last accessed ${formatDateTime(link.lastAccessedAt)}`
                            : "No authorized views recorded yet"
                        }
                      >
                        {link.viewCount.toLocaleString()}
                      </td>
                      <td
                        className="hidden sm:table-cell px-4 py-3 text-xs text-muted-foreground whitespace-nowrap"
                        title={formatDateTime(link.expiresAt)}
                      >
                        {link.status === "REVOKED" && link.revokedAt
                          ? `Revoked ${formatRelativeDate(link.revokedAt)}`
                          : formatRelativeDate(link.expiresAt)}
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        {canManage ? (
                          <div className="inline-flex items-center gap-1">
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              onClick={() => openEditDialog(link)}
                              title="Edit link settings"
                              className="h-7 px-2 text-xs"
                            >
                              <Settings2 className="h-3.5 w-3.5" />
                              <span className="sr-only sm:not-sr-only">Edit</span>
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              onClick={() => setRegenTarget(link)}
                              title="Regenerate link and QR code"
                              className="h-7 px-2 text-xs"
                            >
                              <RefreshCw className="h-3.5 w-3.5" />
                              <span className="sr-only">Regenerate</span>
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="sm"
                              onClick={() => setRevokeTarget(link)}
                              title="Revoke sharing link"
                              className="h-7 px-2 text-xs text-destructive hover:bg-destructive/10 hover:text-destructive"
                            >
                              <Ban className="h-3.5 w-3.5" strokeWidth={1.75} />
                              <span className="sr-only">Revoke</span>
                            </Button>
                          </div>
                        ) : (
                          <span className="text-xs text-muted-foreground">—</span>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {totalPages > 1 && (
        <div className="flex items-center justify-between gap-4 pt-1">
          <p className="text-xs font-mono text-muted-foreground tabular-nums">
            Page {page} of {totalPages} · {totalItems.toLocaleString()} shown
          </p>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1 || isFetching}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-3.5 w-3.5" />
              Previous
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= totalPages || isFetching}
              onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
            >
              Next
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      <p className="text-[11px] text-muted-foreground">
        Download counts reflect atomic download authorizations issued by OBSTRIX. Views count
        authorized opens only (excluding failed password attempts and range-seek chunks).
      </p>

      {/* Edit settings dialog */}
      <Dialog
        open={Boolean(editTarget)}
        onOpenChange={(next) => (!savingEdit && !next ? setEditTarget(null) : undefined)}
      >
        <DialogContent className="sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>Edit share link settings</DialogTitle>
            <DialogDescription className="truncate">
              {editTarget?.displayName} (v{editTarget?.versionNumber}). Changing policies invalidates
              currently unlocked visitor sessions immediately.
            </DialogDescription>
          </DialogHeader>

          <div className="space-y-4">
            <div className="space-y-1.5">
              <label htmlFor="edit-access-mode" className="text-xs font-medium text-foreground">
                Permissions
              </label>
              <select
                id="edit-access-mode"
                value={editAccessMode}
                onChange={(e) => setEditAccessMode(e.target.value as ShareAccessMode)}
                className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              >
                <option value="PREVIEW_AND_DOWNLOAD">View &amp; download</option>
                <option value="PREVIEW_ONLY">View only</option>
                <option value="DOWNLOAD_ONLY">Download only</option>
              </select>
            </div>

            <div className="space-y-1.5">
              <label htmlFor="edit-expiry" className="text-xs font-medium text-foreground">
                Reset expiration from now (optional)
              </label>
              <select
                id="edit-expiry"
                value={editExpiryPreset}
                onChange={(e) => setEditExpiryPreset(e.target.value as "" | ShareExpiryPreset)}
                className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              >
                <option value="">
                  Keep current ({editTarget ? formatDateTime(editTarget.expiresAt) : ""})
                </option>
                {EXPIRY_PRESET_LABELS.map((opt) => (
                  <option key={opt.value} value={opt.value}>
                    {opt.label} from now
                  </option>
                ))}
              </select>
            </div>

            <div className="space-y-2">
              <div className="flex items-center justify-between">
                <span className="text-xs font-medium text-foreground">Download limit</span>
                <label className="flex items-center gap-1.5 text-xs text-muted-foreground">
                  <input
                    type="checkbox"
                    checked={editUnlimited}
                    onChange={(e) => setEditUnlimited(e.target.checked)}
                    className="accent-primary"
                  />
                  Unlimited
                </label>
              </div>
              {!editUnlimited && (
                <div className="flex items-center gap-2">
                  <input
                    type="number"
                    min={Math.max(1, editTarget?.downloadsConsumed ?? 1)}
                    max={1_000_000}
                    value={editMaxDownloads}
                    onChange={(e) => setEditMaxDownloads(e.target.value)}
                    className="h-9 w-36 rounded-lg border border-input bg-background px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  />
                  <span className="text-[11px] text-muted-foreground">
                    Already used: {editTarget?.downloadsConsumed ?? 0}
                  </span>
                </div>
              )}
            </div>

            <div className="space-y-2 rounded-lg border border-border bg-secondary/30 p-3">
              <span className="text-xs font-medium text-foreground">Password protection</span>
              <div className="flex flex-wrap gap-2">
                <button
                  type="button"
                  onClick={() => setEditPasswordAction("keep")}
                  className={cn(
                    "rounded-md border px-2.5 py-1 text-xs",
                    editPasswordAction === "keep"
                      ? "border-primary bg-primary/10 text-foreground"
                      : "border-border text-muted-foreground"
                  )}
                >
                  {editTarget?.passwordProtected ? "Keep password" : "No password"}
                </button>
                <button
                  type="button"
                  onClick={() => setEditPasswordAction("set")}
                  className={cn(
                    "rounded-md border px-2.5 py-1 text-xs",
                    editPasswordAction === "set"
                      ? "border-primary bg-primary/10 text-foreground"
                      : "border-border text-muted-foreground"
                  )}
                >
                  {editTarget?.passwordProtected ? "Change password" : "Set password"}
                </button>
                {editTarget?.passwordProtected && (
                  <button
                    type="button"
                    onClick={() => setEditPasswordAction("remove")}
                    className={cn(
                      "rounded-md border px-2.5 py-1 text-xs",
                      editPasswordAction === "remove"
                        ? "border-destructive bg-destructive/10 text-destructive"
                        : "border-border text-muted-foreground"
                    )}
                  >
                    Remove password
                  </button>
                )}
              </div>

              {editPasswordAction === "set" && (
                <div className="grid grid-cols-1 gap-2 pt-1 sm:grid-cols-2">
                  <div className="relative">
                    <input
                      type={editShowPw ? "text" : "password"}
                      value={editNewPassword}
                      onChange={(e) => setEditNewPassword(e.target.value)}
                      autoComplete="new-password"
                      placeholder="New password (min 8)"
                      className="h-9 w-full rounded-lg border border-input bg-background pl-3 pr-9 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                    />
                    <button
                      type="button"
                      onClick={() => setEditShowPw((s) => !s)}
                      aria-label={editShowPw ? "Hide password" : "Show password"}
                      className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
                    >
                      {editShowPw ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                    </button>
                  </div>
                  <input
                    type={editShowPw ? "text" : "password"}
                    value={editConfirmPassword}
                    onChange={(e) => setEditConfirmPassword(e.target.value)}
                    autoComplete="new-password"
                    placeholder="Confirm password"
                    className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  />
                </div>
              )}
            </div>

            {editError && (
              <div
                role="alert"
                className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
              >
                {editError}
              </div>
            )}
          </div>

          <DialogFooter>
            <Button variant="outline" onClick={() => setEditTarget(null)} disabled={savingEdit}>
              Cancel
            </Button>
            <Button onClick={() => void handleSaveEdit()} disabled={savingEdit}>
              {savingEdit && <Loader2 className="h-4 w-4 animate-spin" />}
              Save changes
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Regenerate confirmation */}
      <Dialog
        open={Boolean(regenTarget)}
        onOpenChange={(next) => (!regenerating && !next ? setRegenTarget(null) : undefined)}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Regenerate share link?</DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              This replaces the URL for{" "}
              <span className="font-medium text-foreground">{regenTarget?.displayName}</span> with a
              brand-new token and invalidates the old URL and any active visitor sessions. Your
              password, expiration, and download limit settings remain intact.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRegenTarget(null)} disabled={regenerating}>
              Cancel
            </Button>
            <Button onClick={() => void handleConfirmRegenerate()} disabled={regenerating}>
              {regenerating && <Loader2 className="h-4 w-4 animate-spin" />}
              Regenerate link
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Regenerated one-time URL + QR */}
      <Dialog
        open={Boolean(regeneratedResult)}
        onOpenChange={(next) => {
          if (!next) {
            setRegeneratedResult(null);
            setQrOpen(false);
            setCopiedRegen(false);
          }
        }}
      >
        <DialogContent className="sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>New share link ready</DialogTitle>
            <DialogDescription>
              Copy this URL or open its QR code now. It will not be displayed again.
            </DialogDescription>
          </DialogHeader>
          {regeneratedResult && (
            <div className="flex items-center gap-2">
              <input
                type="text"
                readOnly
                value={regeneratedResult.shareUrl}
                aria-label="Regenerated sharing link"
                onFocus={(e) => e.currentTarget.select()}
                className="h-9 flex-1 rounded-lg border border-input bg-secondary/40 px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
              />
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={async () => {
                  try {
                    await navigator.clipboard.writeText(regeneratedResult.shareUrl);
                    setCopiedRegen(true);
                    toast.success("New share link copied");
                    window.setTimeout(() => setCopiedRegen(false), 2000);
                  } catch {
                    toast.error("Copy manually from the text box.");
                  }
                }}
              >
                {copiedRegen ? <Check className="h-3.5 w-3.5 text-primary" /> : <Copy className="h-3.5 w-3.5" />}
                {copiedRegen ? "Copied" : "Copy"}
              </Button>
            </div>
          )}
          <DialogFooter className="flex-row gap-2 sm:justify-between">
            <Button type="button" variant="outline" size="sm" onClick={() => setQrOpen(true)}>
              <QrCode className="h-3.5 w-3.5" />
              Show QR code
            </Button>
            <Button
              onClick={() => {
                setRegeneratedResult(null);
                setQrOpen(false);
              }}
            >
              Done
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {regeneratedResult && (
        <ShareQrDialog
          open={qrOpen}
          onOpenChange={setQrOpen}
          shareUrl={regeneratedResult.shareUrl}
          fileName={regeneratedResult.displayName}
          passwordProtected={regeneratedResult.passwordProtected}
        />
      )}

      {/* Revoke confirmation */}
      <Dialog
        open={Boolean(revokeTarget)}
        onOpenChange={(next) => (!revoking && !next ? setRevokeTarget(null) : undefined)}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Revoke sharing link?</DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              Anyone with the link for{" "}
              <span className="font-medium text-foreground">{revokeTarget?.displayName}</span> (v
              {revokeTarget?.versionNumber}) will immediately lose access. Revoked links cannot be
              reactivated.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRevokeTarget(null)} disabled={revoking}>
              Cancel
            </Button>
            <Button
              variant="destructive"
              onClick={() => void handleConfirmRevoke()}
              disabled={revoking}
            >
              {revoking && <Loader2 className="h-4 w-4 animate-spin" />}
              {revoking ? "Revoking…" : "Revoke link"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
