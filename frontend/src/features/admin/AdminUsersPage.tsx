import { useEffect, useMemo, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  Ban,
  Check,
  CheckCircle2,
  ChevronLeft,
  ChevronRight,
  HardDrive,
  Loader2,
  RotateCcw,
  Search,
  SlidersHorizontal,
  UserCheck,
  XCircle,
} from "lucide-react";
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
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Progress } from "@/components/ui/progress";
import { Skeleton } from "@/components/ui/skeleton";
import { useAuth } from "@/features/auth/AuthContext";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  ADMIN_QUERY_KEY,
  approveAdminUser,
  bulkApproveAdminUsers,
  fetchAdminUsers,
  reactivateAdminUser,
  rejectAdminUser,
  suspendAdminUser,
  updateAdminUserQuota,
} from "./api";
import { StatusBadge } from "./AdminPrimitives";
import type { AdminUserRow, ApprovalStatusFilter } from "./types";

const PAGE_SIZE = 20;
const MIB = 1024 * 1024;
const GIB = 1024 * 1024 * 1024;

type ConfirmActionType = "approve" | "reject" | "suspend" | "reactivate" | "bulk-approve";

interface ConfirmState {
  type: ConfirmActionType;
  user?: AdminUserRow;
  userIds?: string[];
}

function getInitials(email: string): string {
  const local = email.split("@")[0] ?? email;
  const parts = local.split(/[._-]+/).filter(Boolean);
  if (parts.length >= 2) {
    return (parts[0][0] + parts[1][0]).toUpperCase();
  }
  return local.slice(0, 2).toUpperCase();
}

export default function AdminUsersPage() {
  const { user: currentAdmin } = useAuth();
  const queryClient = useQueryClient();

  const [statusFilter, setStatusFilter] = useState<ApprovalStatusFilter>("ALL");
  const [searchInput, setSearchInput] = useState("");
  const [debouncedQ, setDebouncedQ] = useState("");
  const [page, setPage] = useState(1);
  const [selectedIds, setSelectedIds] = useState<Set<string>>(new Set());

  const [confirmState, setConfirmState] = useState<ConfirmState | null>(null);
  const [actionReason, setActionReason] = useState("");
  const [approveQuotaPreset, setApproveQuotaPreset] = useState<string>("default");
  const [approveCustomAmount, setApproveCustomAmount] = useState("500");
  const [approveCustomUnit, setApproveCustomUnit] = useState<"MiB" | "GiB">("MiB");
  const [approveQuotaError, setApproveQuotaError] = useState<string | null>(null);

  const [quotaTarget, setQuotaTarget] = useState<AdminUserRow | null>(null);
  const [quotaUnit, setQuotaUnit] = useState<"MiB" | "GiB">("MiB");
  const [quotaAmount, setQuotaAmount] = useState("");
  const [quotaReason, setQuotaReason] = useState("");
  const [quotaError, setQuotaError] = useState<string | null>(null);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedQ(searchInput.trim());
      setPage(1);
      setSelectedIds(new Set());
    }, 300);
    return () => window.clearTimeout(timer);
  }, [searchInput]);

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [
      ...ADMIN_QUERY_KEY,
      "users",
      { page, size: PAGE_SIZE, q: debouncedQ, status: statusFilter },
    ],
    queryFn: () =>
      fetchAdminUsers({ page, size: PAGE_SIZE, q: debouncedQ, status: statusFilter }),
    placeholderData: (prev) => prev,
  });

  const items = useMemo(() => data?.items ?? [], [data?.items]);
  const totalPages = data?.totalPages ?? 0;
  const counts = data?.counts;
  const platformBudget = data?.platformBudget;

  const eligiblePendingOnPage = useMemo(
    () =>
      items.filter(
        (u) =>
          u.approvalStatus === "PENDING_APPROVAL" &&
          u.accountStatus === "ACTIVE" &&
          u.emailVerified
      ),
    [items]
  );

  const selectedPendingCount = useMemo(
    () => eligiblePendingOnPage.filter((u) => selectedIds.has(u.userId)).length,
    [eligiblePendingOnPage, selectedIds]
  );

  const invalidateAdmin = async () => {
    await queryClient.invalidateQueries({ queryKey: ADMIN_QUERY_KEY });
  };

  const singleActionMutation = useMutation({
    mutationFn: async (vars: {
      type: Exclude<ConfirmActionType, "bulk-approve">;
      userId: string;
      reason: string;
      maxQuotaBytes?: number;
    }) => {
      switch (vars.type) {
        case "approve":
          return approveAdminUser(vars.userId, vars.reason, vars.maxQuotaBytes);
        case "reject":
          return rejectAdminUser(vars.userId, vars.reason);
        case "suspend":
          return suspendAdminUser(vars.userId, vars.reason);
        case "reactivate":
          return reactivateAdminUser(vars.userId, vars.reason);
      }
    },
    onSuccess: async (res, vars) => {
      setConfirmState(null);
      setActionReason("");
      await invalidateAdmin();
      if (vars.type === "approve") {
        toast.success(`Approved ${res.email}`);
      } else if (vars.type === "reject") {
        toast.success(`Rejected ${res.email}`);
      } else if (vars.type === "suspend") {
        const extras: string[] = [];
        if (res.sessionsInvalidated > 0) extras.push(`${res.sessionsInvalidated} session(s) revoked`);
        if (res.sharesRevoked > 0) extras.push(`${res.sharesRevoked} share link(s) revoked`);
        if (res.uploadsCancelled > 0) extras.push(`${res.uploadsCancelled} upload(s) cancelled`);
        toast.success(
          extras.length > 0 ? `Suspended ${res.email} (${extras.join(", ")})` : `Suspended ${res.email}`
        );
      } else {
        toast.success(`Reactivated ${res.email}. Previously revoked share links remain revoked.`);
      }
    },
    onError: (err) => {
      toast.error(toApiClientError(err).message);
    },
  });

  const bulkApproveMutation = useMutation({
    mutationFn: async (vars: { userIds: string[]; reason: string }) =>
      bulkApproveAdminUsers(vars.userIds, vars.reason),
    onSuccess: async (res) => {
      setConfirmState(null);
      setActionReason("");
      setSelectedIds(new Set());
      await invalidateAdmin();
      if (res.failedItems.length > 0) {
        toast.warning(
          `Approved ${res.approvedCount}, skipped ${res.skippedCount}, ${res.failedItems.length} could not be approved.`
        );
      } else {
        toast.success(
          `Approved ${res.approvedCount} account${res.approvedCount === 1 ? "" : "s"}${
            res.skippedCount > 0 ? ` (${res.skippedCount} already approved)` : ""
          }.`
        );
      }
    },
    onError: (err) => {
      toast.error(toApiClientError(err).message);
    },
  });

  const quotaMutation = useMutation({
    mutationFn: async (vars: { userId: string; maxQuotaBytes: number; reason: string }) =>
      updateAdminUserQuota(vars.userId, vars.maxQuotaBytes, vars.reason),
    onSuccess: async (res) => {
      const targetEmail = quotaTarget?.email ?? "account";
      setQuotaTarget(null);
      setQuotaReason("");
      setQuotaError(null);
      await invalidateAdmin();
      toast.success(`Updated storage quota for ${targetEmail} to ${formatBytes(res.newQuotaBytes)}.`);
    },
    onError: (err) => {
      const apiErr = toApiClientError(err);
      setQuotaError(apiErr.message);
    },
  });

  const openQuotaDialog = (row: AdminUserRow) => {
    setQuotaTarget(row);
    setQuotaError(null);
    setQuotaReason("");
    if (row.maxQuotaBytes >= GIB && row.maxQuotaBytes % GIB === 0) {
      setQuotaUnit("GiB");
      setQuotaAmount(String(row.maxQuotaBytes / GIB));
    } else {
      setQuotaUnit("MiB");
      setQuotaAmount(String(Math.max(1, Math.round((row.maxQuotaBytes / MIB) * 100) / 100)));
    }
  };

  const handleSaveQuota = () => {
    if (!quotaTarget) return;
    setQuotaError(null);
    const parsed = Number(quotaAmount);
    if (!Number.isFinite(parsed) || parsed <= 0) {
      setQuotaError("Enter a positive storage limit.");
      return;
    }
    const factor = quotaUnit === "GiB" ? GIB : MIB;
    const bytes = Math.round(parsed * factor);
    const minRequired = quotaTarget.usedBytes + quotaTarget.reservedBytes;
    if (bytes < minRequired) {
      setQuotaError(
        `Quota cannot be reduced below current used and reserved bytes (${formatBytes(minRequired)}).`
      );
      return;
    }
    quotaMutation.mutate({ userId: quotaTarget.userId, maxQuotaBytes: bytes, reason: quotaReason });
  };

  const toggleRowSelection = (userId: string) => {
    setSelectedIds((prev) => {
      const next = new Set(prev);
      if (next.has(userId)) {
        next.delete(userId);
      } else {
        next.add(userId);
      }
      return next;
    });
  };

  const toggleSelectAllPending = () => {
    const allSelected =
      eligiblePendingOnPage.length > 0 &&
      eligiblePendingOnPage.every((u) => selectedIds.has(u.userId));
    if (allSelected) {
      setSelectedIds(new Set());
    } else {
      setSelectedIds(new Set(eligiblePendingOnPage.map((u) => u.userId)));
    }
  };

  const filterTabs: { value: ApprovalStatusFilter; label: string; count?: number }[] = [
    { value: "ALL", label: "All Users", count: counts?.all },
    { value: "PENDING_APPROVAL", label: "Pending Approval", count: counts?.pendingApproval },
    { value: "APPROVED", label: "Approved", count: counts?.approved },
    { value: "REJECTED", label: "Rejected", count: counts?.rejected },
    { value: "SUSPENDED", label: "Suspended", count: counts?.suspended },
    { value: "PENDING_DELETION", label: "Pending Deletion" },
    { value: "PURGING", label: "Purging" },
    { value: "PURGED", label: "Purged" },
  ];

  const budgetPercent = platformBudget && platformBudget.maxPlatformBytes > 0
    ? Math.min(100, Math.round((platformBudget.accountedBytes / platformBudget.maxPlatformBytes) * 1000) / 10)
    : 0;
  const budgetWarning =
    platformBudget != null && budgetPercent >= platformBudget.warningThresholdPercent;

  const isBusy = singleActionMutation.isPending || bulkApproveMutation.isPending;

  return (
    <div className="space-y-4">
      {/* Platform managed storage budget overview */}
      {platformBudget && (
        <div
          className={cn(
            "rounded-xl border p-4 shadow-subtle space-y-2.5",
            budgetWarning
              ? "border-warning/40 bg-warning/10"
              : "border-border bg-card"
          )}
        >
          <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
            <div className="flex items-center gap-2">
              {budgetWarning ? (
                <AlertTriangle className="h-4 w-4 text-warning shrink-0" />
              ) : (
                <HardDrive className="h-4 w-4 text-primary shrink-0" />
              )}
              <span className="text-sm font-medium text-foreground">
                Platform Storage Budget
              </span>
              {budgetWarning && (
                <Badge variant="warning">Near capacity ({budgetPercent.toFixed(1)}%)</Badge>
              )}
            </div>
            <div className="text-xs font-mono tabular-nums text-muted-foreground">
              <span className="font-semibold text-foreground">
                {formatBytes(platformBudget.accountedBytes)}
              </span>{" "}
              / {formatBytes(platformBudget.maxPlatformBytes)} used &amp; reserved
              {" · "}
              {formatBytes(platformBudget.allocatedQuotaBytes)} allocated
            </div>
          </div>
          <Progress value={budgetPercent} className="h-2" />
          <p className="text-[11px] text-muted-foreground">
            Global uploads pause automatically before exceeding this managed application budget.
            Keep headroom for provider overhead, incomplete uploads, and cleanup delays; application quotas
            do not guarantee zero external provider charges.
          </p>
        </div>
      )}

      {/* Status filter pills */}
      <div className="flex flex-wrap items-center gap-1.5" role="tablist" aria-label="Filter users by approval status">
        {filterTabs.map((tab) => {
          const active = statusFilter === tab.value;
          return (
            <button
              key={tab.value}
              type="button"
              role="tab"
              aria-selected={active}
              onClick={() => {
                setStatusFilter(tab.value);
                setPage(1);
                setSelectedIds(new Set());
              }}
              className={cn(
                "inline-flex items-center gap-1.5 rounded-lg border px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer",
                active
                  ? "border-primary bg-primary text-primary-foreground shadow-xs"
                  : "border-border bg-card text-muted-foreground hover:bg-secondary hover:text-foreground"
              )}
            >
              <span>{tab.label}</span>
              {typeof tab.count === "number" && (
                <span
                  className={cn(
                    "rounded-md px-1.5 py-0.2 font-mono text-[10px] tabular-nums",
                    active
                      ? "bg-primary-foreground/20 text-primary-foreground"
                      : tab.value === "PENDING_APPROVAL" && tab.count > 0
                        ? "bg-warning/20 text-warning font-semibold"
                        : "bg-muted text-muted-foreground"
                  )}
                >
                  {tab.count.toLocaleString()}
                </span>
              )}
            </button>
          );
        })}
      </div>

      {/* Search + bulk approval toolbar */}
      <div className="flex flex-col gap-3 lg:flex-row lg:items-center lg:justify-between">
        <div className="relative flex-1 max-w-md">
          <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          <Input
            type="search"
            placeholder="Search accounts by email…"
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            className="pl-9"
          />
        </div>

        <div className="flex flex-wrap items-center gap-2">
          {eligiblePendingOnPage.length > 0 && (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={toggleSelectAllPending}
            >
              <Check className="h-3.5 w-3.5" />
              {eligiblePendingOnPage.every((u) => selectedIds.has(u.userId))
                ? "Clear selection"
                : `Select pending (${eligiblePendingOnPage.length})`}
            </Button>
          )}

          {selectedPendingCount > 0 && (
            <Button
              type="button"
              size="sm"
              onClick={() => {
                setActionReason("");
                setConfirmState({
                  type: "bulk-approve",
                  userIds: eligiblePendingOnPage
                    .filter((u) => selectedIds.has(u.userId))
                    .map((u) => u.userId),
                });
              }}
            >
              <UserCheck className="h-3.5 w-3.5" />
              Approve selected ({selectedPendingCount})
            </Button>
          )}

          <p className="text-xs text-muted-foreground tabular-nums">
            {data
              ? `${data.totalItems.toLocaleString()} account${data.totalItems === 1 ? "" : "s"}`
              : "Loading…"}
          </p>
        </div>
      </div>

      {isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
          <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
            Retry
          </Button>
        </div>
      ) : isLoading ? (
        <Skeleton className="h-64 rounded-xl" />
      ) : items.length === 0 ? (
        <div className="rounded-xl border border-dashed border-border bg-card p-12 text-center text-sm text-muted-foreground">
          {statusFilter === "PENDING_APPROVAL"
            ? "No pending registration requests right now."
            : "No user accounts matched your filters."}
        </div>
      ) : (
        <div className="overflow-hidden rounded-xl border border-border bg-card shadow-xs">
          {/* Mobile stacked cards (zero horizontal scrolling) */}
          <div className="divide-y divide-border md:hidden">
            {items.map((row) => {
              const isSelf = row.userId === currentAdmin?.userId;
              const canSelect =
                row.approvalStatus === "PENDING_APPROVAL" &&
                row.accountStatus === "ACTIVE" &&
                row.emailVerified;
              const totalUsed = row.usedBytes + row.reservedBytes;
              return (
                <div key={`m-${row.userId}`} className="p-4 space-y-3">
                  <div className="flex items-start gap-2.5 min-w-0">
                    <input
                      type="checkbox"
                      aria-label={`Select ${row.email}`}
                      className="mt-1 h-4 w-4 shrink-0 rounded border-input accent-primary cursor-pointer disabled:cursor-not-allowed disabled:opacity-30"
                      disabled={!canSelect}
                      checked={selectedIds.has(row.userId)}
                      onChange={() => toggleRowSelection(row.userId)}
                    />
                    <span
                      aria-hidden="true"
                      className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-full border border-border bg-secondary text-[11px] font-semibold text-foreground"
                    >
                      {getInitials(row.email)}
                    </span>
                    <div className="min-w-0 flex-1">
                      <p className="break-all text-sm font-medium text-foreground">
                        {row.email}
                        {isSelf && (
                          <span className="ml-1.5 text-[10px] font-normal text-muted-foreground">(you)</span>
                        )}
                      </p>
                      <p className="text-[11px] text-muted-foreground">
                        Registered {formatDateTime(row.createdAt)}
                      </p>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-1.5 pl-6">
                    <Badge variant={row.role === "ADMIN" ? "default" : "outline"}>{row.role}</Badge>
                    {row.emailVerified ? (
                      <Badge variant="success">Verified</Badge>
                    ) : (
                      <Badge variant="warning">Unverified</Badge>
                    )}
                    <StatusBadge status={row.approvalStatus} />
                    {row.accountStatus === "DISABLED" && (
                      <Badge variant="destructive" className="text-[10px]">Pending Deletion</Badge>
                    )}
                    {row.accountStatus === "PURGING" && (
                      <Badge variant="warning" className="text-[10px]">Purging ({row.purgeAttempts ?? 0})</Badge>
                    )}
                    {row.accountStatus === "PURGED" && (
                      <Badge variant="secondary" className="text-[10px]">Purged</Badge>
                    )}
                  </div>
                  <div className="grid grid-cols-2 gap-2 pl-6 text-xs">
                    <div>
                      <p className="text-[11px] text-muted-foreground">Files</p>
                      <p className="font-mono tabular-nums text-foreground">{row.activeFileCount.toLocaleString()}</p>
                    </div>
                    <div>
                      <p className="text-[11px] text-muted-foreground">Storage</p>
                      <p className="font-mono tabular-nums text-foreground">
                        {formatBytes(totalUsed)} / {formatBytes(row.maxQuotaBytes)}
                      </p>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-2 pl-6">
                    {row.approvalStatus === "PENDING_APPROVAL" && (
                      <>
                        <Button
                          type="button"
                          size="sm"
                          className="h-9 px-3 text-xs"
                          disabled={!row.emailVerified}
                          onClick={() => {
                            setActionReason("");
                            setApproveQuotaPreset("default");
                            setApproveQuotaError(null);
                            setConfirmState({ type: "approve", user: row });
                          }}
                        >
                          <CheckCircle2 className="h-3.5 w-3.5" />
                          Approve
                        </Button>
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-9 px-3 text-xs text-destructive hover:text-destructive"
                          onClick={() => {
                            setActionReason("");
                            setConfirmState({ type: "reject", user: row });
                          }}
                        >
                          <XCircle className="h-3.5 w-3.5" />
                          Reject
                        </Button>
                      </>
                    )}
                    {row.approvalStatus === "APPROVED" && (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-9 px-3 text-xs"
                        disabled={isSelf}
                        onClick={() => {
                          setActionReason("");
                          setConfirmState({ type: "suspend", user: row });
                        }}
                      >
                        <Ban className="h-3.5 w-3.5" />
                        Suspend
                      </Button>
                    )}
                    {row.approvalStatus === "SUSPENDED" && (
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-9 px-3 text-xs"
                        onClick={() => {
                          setActionReason("");
                          setConfirmState({ type: "reactivate", user: row });
                        }}
                      >
                        <RotateCcw className="h-3.5 w-3.5" />
                        Reactivate
                      </Button>
                    )}
                    <Button
                      type="button"
                      variant="ghost"
                      size="sm"
                      className="h-9 px-3 text-xs"
                      onClick={() => openQuotaDialog(row)}
                    >
                      <SlidersHorizontal className="h-3.5 w-3.5" />
                      Quota
                    </Button>
                  </div>
                </div>
              );
            })}
          </div>
          <div className="hidden md:block overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="w-10 px-4 py-3">
                    <input
                      type="checkbox"
                      aria-label="Select all eligible pending accounts on this page"
                      className="h-4 w-4 rounded border-input accent-primary cursor-pointer disabled:cursor-not-allowed disabled:opacity-40"
                      disabled={eligiblePendingOnPage.length === 0}
                      checked={
                        eligiblePendingOnPage.length > 0 &&
                        eligiblePendingOnPage.every((u) => selectedIds.has(u.userId))
                      }
                      onChange={toggleSelectAllPending}
                    />
                  </th>
                  <th className="px-3 py-3">Account</th>
                  <th className="px-3 py-3">Role</th>
                  <th className="px-3 py-3">Email</th>
                  <th className="px-3 py-3">Approval</th>
                  <th className="px-3 py-3 text-right">Files</th>
                  <th className="px-3 py-3 text-right">Storage used / limit</th>
                  <th className="px-4 py-3 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border text-sm">
                {items.map((row) => {
                  const isSelf = row.userId === currentAdmin?.userId;
                  const canSelect =
                    row.approvalStatus === "PENDING_APPROVAL" &&
                    row.accountStatus === "ACTIVE" &&
                    row.emailVerified;
                  const totalUsed = row.usedBytes + row.reservedBytes;
                  return (
                    <tr key={row.userId} className="hover:bg-secondary/30 transition-colors">
                      <td className="px-4 py-3 align-middle">
                        <input
                          type="checkbox"
                          aria-label={`Select ${row.email}`}
                          className="h-4 w-4 rounded border-input accent-primary cursor-pointer disabled:cursor-not-allowed disabled:opacity-30"
                          disabled={!canSelect}
                          checked={selectedIds.has(row.userId)}
                          onChange={() => toggleRowSelection(row.userId)}
                        />
                      </td>
                      <td className="px-3 py-3">
                        <div className="flex items-center gap-2.5 min-w-0">
                          <span
                            aria-hidden="true"
                            className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-full border border-border bg-secondary text-[11px] font-semibold text-foreground"
                          >
                            {getInitials(row.email)}
                          </span>
                          <div className="min-w-0">
                            <p className="truncate font-medium text-foreground max-w-[240px]">
                              {row.email}
                              {isSelf && (
                                <span className="ml-1.5 text-[10px] font-normal text-muted-foreground">
                                  (you)
                                </span>
                              )}
                            </p>
                            <p className="text-[11px] text-muted-foreground">
                              Registered {formatDateTime(row.createdAt)}
                            </p>
                          </div>
                        </div>
                      </td>
                      <td className="px-3 py-3">
                        <Badge variant={row.role === "ADMIN" ? "default" : "outline"}>
                          {row.role}
                        </Badge>
                      </td>
                      <td className="px-3 py-3 whitespace-nowrap">
                        {row.emailVerified ? (
                          <Badge
                            variant="success"
                            title={
                              row.emailVerifiedAt
                                ? `Verified ${formatDateTime(row.emailVerifiedAt)}`
                                : "Email verified"
                            }
                          >
                            Verified
                          </Badge>
                        ) : (
                          <Badge variant="warning" title="Email ownership not yet verified">
                            Unverified
                          </Badge>
                        )}
                      </td>
                      <td className="px-3 py-3">
                        <div className="space-y-1">
                          <StatusBadge status={row.approvalStatus} />
                          {row.accountStatus === "DISABLED" && (
                            <div className="space-y-0.5">
                              <Badge variant="destructive" className="text-[10px]">
                                Pending Deletion
                              </Badge>
                              {row.purgeAfter && (
                                <p className="font-mono text-[10px] text-muted-foreground tabular-nums">
                                  Deadline: {formatDateTime(row.purgeAfter)}
                                </p>
                              )}
                            </div>
                          )}
                          {row.accountStatus === "PURGING" && (
                            <div className="space-y-0.5">
                              <Badge variant="warning" className="text-[10px]">
                                Purging ({row.purgeAttempts ?? 0})
                              </Badge>
                              {row.purgeLastError && (
                                <p className="max-w-[180px] truncate text-[10px] text-destructive" title={row.purgeLastError}>
                                  {row.purgeLastError}
                                </p>
                              )}
                            </div>
                          )}
                          {row.accountStatus === "PURGED" && (
                            <Badge variant="secondary" className="text-[10px]">
                              Purged
                            </Badge>
                          )}
                        </div>
                      </td>
                      <td className="px-3 py-3 text-right font-mono text-xs tabular-nums text-foreground">
                        {row.activeFileCount.toLocaleString()}
                      </td>
                      <td className="px-3 py-3 text-right whitespace-nowrap">
                        <p className="font-mono text-xs tabular-nums text-foreground">
                          {formatBytes(totalUsed)}{" "}
                          <span className="text-muted-foreground">/ {formatBytes(row.maxQuotaBytes)}</span>
                        </p>
                        <p className="text-[10px] font-mono tabular-nums text-muted-foreground">
                          {formatBytes(row.availableBytes)} free
                          {row.reservedBytes > 0 ? ` · ${formatBytes(row.reservedBytes)} reserved` : ""}
                        </p>
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        <div className="inline-flex items-center justify-end gap-1.5">
                          {row.approvalStatus === "PENDING_APPROVAL" && (
                            <>
                              <Button
                                type="button"
                                size="sm"
                                className="h-7 px-2.5 text-xs"
                                disabled={!row.emailVerified}
                                title={
                                  !row.emailVerified
                                    ? "User must verify email address before approval"
                                    : `Approve ${row.email}`
                                }
                                onClick={() => {
                                  setActionReason("");
                                  setApproveQuotaPreset("default");
                                  setApproveQuotaError(null);
                                  setConfirmState({ type: "approve", user: row });
                                }}
                              >
                                <CheckCircle2 className="h-3.5 w-3.5" />
                                Approve
                              </Button>
                              <Button
                                type="button"
                                variant="outline"
                                size="sm"
                                className="h-7 px-2.5 text-xs text-destructive hover:text-destructive"
                                onClick={() => {
                                  setActionReason("");
                                  setConfirmState({ type: "reject", user: row });
                                }}
                              >
                                <XCircle className="h-3.5 w-3.5" />
                                Reject
                              </Button>
                            </>
                          )}

                          {row.approvalStatus === "APPROVED" && (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              className="h-7 px-2.5 text-xs"
                              disabled={isSelf}
                              title={
                                isSelf
                                  ? "You cannot suspend your own administrator account"
                                  : `Suspend ${row.email}`
                              }
                              onClick={() => {
                                setActionReason("");
                                setConfirmState({ type: "suspend", user: row });
                              }}
                            >
                              <Ban className="h-3.5 w-3.5" />
                              Suspend
                            </Button>
                          )}

                          {row.approvalStatus === "SUSPENDED" && (
                            <Button
                              type="button"
                              variant="outline"
                              size="sm"
                              className="h-7 px-2.5 text-xs"
                              onClick={() => {
                                setActionReason("");
                                setConfirmState({ type: "reactivate", user: row });
                              }}
                            >
                              <RotateCcw className="h-3.5 w-3.5" />
                              Reactivate
                            </Button>
                          )}

                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            className="h-7 px-2 text-xs"
                            title={`Edit storage quota for ${row.email}`}
                            onClick={() => openQuotaDialog(row)}
                          >
                            <SlidersHorizontal className="h-3.5 w-3.5" />
                            <span className="hidden xl:inline">Quota</span>
                          </Button>
                        </div>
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
        <div className="flex items-center justify-between">
          <p className="text-xs text-muted-foreground tabular-nums">
            Page {page} of {totalPages}
          </p>
          <div className="flex gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => {
                setPage((p) => p - 1);
                setSelectedIds(new Set());
              }}
            >
              <ChevronLeft className="h-4 w-4" />
              Previous
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= totalPages}
              onClick={() => {
                setPage((p) => p + 1);
                setSelectedIds(new Set());
              }}
            >
              Next
              <ChevronRight className="h-4 w-4" />
            </Button>
          </div>
        </div>
      )}

      <p className="text-[11px] text-muted-foreground">
        Accounts must verify email ownership before they can be approved for storage access.
        Administrators cannot browse or download private file contents owned by other users.
      </p>

      {/* Account action confirmation dialog */}
      <Dialog
        open={confirmState !== null}
        onOpenChange={(open) => {
          if (!open && !isBusy) {
            setConfirmState(null);
            setActionReason("");
          }
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>
              {confirmState?.type === "approve" && "Approve account"}
              {confirmState?.type === "reject" && "Reject registration"}
              {confirmState?.type === "suspend" && "Suspend account"}
              {confirmState?.type === "reactivate" && "Reactivate account"}
              {confirmState?.type === "bulk-approve" &&
                `Approve ${confirmState.userIds?.length ?? 0} selected accounts`}
            </DialogTitle>
            <DialogDescription>
              {confirmState?.type === "approve" &&
                `Grant OBSTRIX storage access to ${confirmState.user?.email}?`}
              {confirmState?.type === "reject" &&
                `Deny access for ${confirmState.user?.email}? Active sessions will be cleared immediately.`}
              {confirmState?.type === "suspend" &&
                `Immediately sign out ${confirmState.user?.email}, revoke all active sharing links, and cancel in-progress uploads? Existing stored files and metadata remain preserved. Previously issued pre-signed storage URLs may remain usable until expiration.`}
              {confirmState?.type === "reactivate" &&
                `Restore OBSTRIX access for ${confirmState.user?.email}? Previously revoked sharing links will remain revoked.`}
              {confirmState?.type === "bulk-approve" &&
                "Each selected account will be validated individually on the server. Eligible pending accounts will gain storage access immediately and be recorded in audit history."}
            </DialogDescription>
          </DialogHeader>

          {confirmState?.type === "approve" && (
            <div className="space-y-2.5 rounded-xl border border-border bg-secondary/35 p-3.5">
              <div className="flex items-center justify-between">
                <Label className="text-xs font-semibold">Initial storage quota</Label>
                {confirmState.user && (
                  <span className="font-mono text-[11px] text-muted-foreground tabular-nums">
                    Current: {formatBytes(confirmState.user.maxQuotaBytes)}
                  </span>
                )}
              </div>
              <div className="flex flex-wrap gap-1.5">
                {(
                  [
                    ["default", "Keep default"],
                    [String(100 * MIB), "100 MiB"],
                    [String(250 * MIB), "250 MiB"],
                    [String(500 * MIB), "500 MiB"],
                    [String(1 * GIB), "1 GiB"],
                    [String(2 * GIB), "2 GiB"],
                    [String(5 * GIB), "5 GiB"],
                    ["custom", "Custom"],
                  ] as const
                ).map(([value, label]) => (
                  <button
                    key={value}
                    type="button"
                    disabled={isBusy}
                    onClick={() => {
                      setApproveQuotaPreset(value);
                      setApproveQuotaError(null);
                    }}
                    className={cn(
                      "rounded-md border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer",
                      approveQuotaPreset === value
                        ? "border-primary bg-primary text-primary-foreground"
                        : "border-border bg-background text-muted-foreground hover:text-foreground"
                    )}
                  >
                    {label}
                  </button>
                ))}
              </div>
              {approveQuotaPreset === "custom" && (
                <div className="flex items-center gap-2 pt-1">
                  <Input
                    type="number"
                    min="1"
                    step="any"
                    aria-label="Custom quota amount"
                    value={approveCustomAmount}
                    onChange={(e) => {
                      setApproveCustomAmount(e.target.value);
                      setApproveQuotaError(null);
                    }}
                    className="h-8 w-28 font-mono text-xs"
                    disabled={isBusy}
                  />
                  <select
                    aria-label="Custom quota unit"
                    value={approveCustomUnit}
                    onChange={(e) => setApproveCustomUnit(e.target.value as "MiB" | "GiB")}
                    className="h-8 rounded-md border border-input bg-background px-2 text-xs"
                    disabled={isBusy}
                  >
                    <option value="MiB">MiB</option>
                    <option value="GiB">GiB</option>
                  </select>
                </div>
              )}
              {approveQuotaError && (
                <p className="text-xs text-destructive">{approveQuotaError}</p>
              )}
              {platformBudget && (
                <p className="text-[11px] text-muted-foreground tabular-nums">
                  Platform allocated: {formatBytes(platformBudget.allocatedQuotaBytes)} of {formatBytes(platformBudget.maxPlatformBytes)} budget.
                </p>
              )}
            </div>
          )}

          <div className="space-y-2 py-2">
            <Label htmlFor="admin-action-reason">Administrative note (optional)</Label>
            <Input
              id="admin-action-reason"
              placeholder="e.g. Approved for testing"
              value={actionReason}
              onChange={(e) => setActionReason(e.target.value)}
              maxLength={500}
              disabled={isBusy}
            />
          </div>

          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={isBusy}
              onClick={() => {
                setConfirmState(null);
                setActionReason("");
              }}
            >
              Cancel
            </Button>
            <Button
              type="button"
              variant={
                confirmState?.type === "reject" || confirmState?.type === "suspend"
                  ? "destructive"
                  : "default"
              }
              disabled={isBusy}
              onClick={() => {
                if (!confirmState) return;
                if (confirmState.type === "bulk-approve") {
                  bulkApproveMutation.mutate({
                    userIds: confirmState.userIds ?? [],
                    reason: actionReason,
                  });
                } else if (confirmState.user) {
                  let maxQuotaBytes: number | undefined;
                  if (confirmState.type === "approve" && approveQuotaPreset !== "default") {
                    if (approveQuotaPreset === "custom") {
                      const num = Number(approveCustomAmount);
                      if (!Number.isFinite(num) || num <= 0) {
                        setApproveQuotaError("Enter a positive custom quota value.");
                        return;
                      }
                      maxQuotaBytes = Math.round(num * (approveCustomUnit === "GiB" ? GIB : MIB));
                    } else {
                      maxQuotaBytes = Number(approveQuotaPreset);
                    }
                    const minRequired =
                      confirmState.user.usedBytes + confirmState.user.reservedBytes;
                    if (maxQuotaBytes < minRequired) {
                      setApproveQuotaError(
                        `Quota cannot be below used + reserved bytes (${formatBytes(minRequired)}).`
                      );
                      return;
                    }
                  }
                  singleActionMutation.mutate({
                    type: confirmState.type,
                    userId: confirmState.user.userId,
                    reason: actionReason,
                    maxQuotaBytes,
                  });
                }
              }}
            >
              {isBusy && <Loader2 className="h-4 w-4 animate-spin" />}
              {confirmState?.type === "approve" && "Approve account"}
              {confirmState?.type === "reject" && "Reject account"}
              {confirmState?.type === "suspend" && "Suspend account"}
              {confirmState?.type === "reactivate" && "Reactivate account"}
              {confirmState?.type === "bulk-approve" && "Approve selected"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Edit user quota dialog */}
      <Dialog
        open={quotaTarget !== null}
        onOpenChange={(open) => {
          if (!open && !quotaMutation.isPending) {
            setQuotaTarget(null);
            setQuotaError(null);
          }
        }}
      >
        <DialogContent>
          <DialogHeader>
            <DialogTitle>Edit storage quota</DialogTitle>
            <DialogDescription>
              Adjust the individual storage limit for {quotaTarget?.email}.
            </DialogDescription>
          </DialogHeader>

          {quotaTarget && (
            <div className="space-y-4 py-1">
              <div className="grid grid-cols-3 gap-2 rounded-lg border border-border bg-secondary/40 p-3 text-xs">
                <div>
                  <p className="text-muted-foreground">Used</p>
                  <p className="mt-0.5 font-mono font-medium text-foreground">
                    {formatBytes(quotaTarget.usedBytes)}
                  </p>
                </div>
                <div>
                  <p className="text-muted-foreground">Reserved</p>
                  <p className="mt-0.5 font-mono font-medium text-foreground">
                    {formatBytes(quotaTarget.reservedBytes)}
                  </p>
                </div>
                <div>
                  <p className="text-muted-foreground">Minimum</p>
                  <p className="mt-0.5 font-mono font-medium text-foreground">
                    {formatBytes(quotaTarget.usedBytes + quotaTarget.reservedBytes)}
                  </p>
                </div>
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="admin-quota-input">New storage limit</Label>
                <div className="flex gap-2">
                  <Input
                    id="admin-quota-input"
                    type="number"
                    min="1"
                    step="any"
                    value={quotaAmount}
                    onChange={(e) => setQuotaAmount(e.target.value)}
                    disabled={quotaMutation.isPending}
                  />
                  <div
                    className="inline-flex rounded-lg border border-input bg-card p-0.5 shrink-0"
                    role="group"
                    aria-label="Quota unit"
                  >
                    {(["MiB", "GiB"] as const).map((unit) => (
                      <button
                        key={unit}
                        type="button"
                        onClick={() => setQuotaUnit(unit)}
                        className={cn(
                          "rounded-md px-3 py-1 text-xs font-medium cursor-pointer transition-colors",
                          quotaUnit === unit
                            ? "bg-primary text-primary-foreground"
                            : "text-muted-foreground hover:text-foreground"
                        )}
                      >
                        {unit}
                      </button>
                    ))}
                  </div>
                </div>
                {Number.isFinite(Number(quotaAmount)) && Number(quotaAmount) > 0 && (
                  <p className="text-[11px] font-mono text-muted-foreground">
                    = {formatBytes(Math.round(Number(quotaAmount) * (quotaUnit === "GiB" ? GIB : MIB)))} (
                    {Math.round(
                      Number(quotaAmount) * (quotaUnit === "GiB" ? GIB : MIB)
                    ).toLocaleString()}{" "}
                    bytes)
                  </p>
                )}
              </div>

              <div className="space-y-1.5">
                <Label htmlFor="admin-quota-reason">Administrative note (optional)</Label>
                <Input
                  id="admin-quota-reason"
                  placeholder="e.g. Increased for multipart upload testing"
                  value={quotaReason}
                  onChange={(e) => setQuotaReason(e.target.value)}
                  maxLength={500}
                  disabled={quotaMutation.isPending}
                />
              </div>

              {quotaError && (
                <div
                  role="alert"
                  className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
                >
                  {quotaError}
                </div>
              )}
            </div>
          )}

          <DialogFooter>
            <Button
              type="button"
              variant="outline"
              disabled={quotaMutation.isPending}
              onClick={() => setQuotaTarget(null)}
            >
              Cancel
            </Button>
            <Button
              type="button"
              disabled={quotaMutation.isPending}
              onClick={handleSaveQuota}
            >
              {quotaMutation.isPending && <Loader2 className="h-4 w-4 animate-spin" />}
              Save quota
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
