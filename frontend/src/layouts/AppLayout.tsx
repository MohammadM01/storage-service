import { lazy, Suspense, useEffect, useRef, useState, type ChangeEvent } from "react";
import { NavLink, Outlet, useLocation, useMatch, useNavigate } from "react-router-dom";
import {
  Activity,
  ArrowDown,
  ArrowUp,
  ChevronDown,
  Clock,
  FileUp,
  FolderOpen,
  FolderUp,
  Link2,
  LogOut,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  Pin,
  Search,
  Shield,
  ShieldCheck,
  Star,
  Trash2,
  Upload,
  UploadCloud,
  Users,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { ThemeToggle } from "@/components/ThemeToggle";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Sheet, SheetContent, SheetTitle } from "@/components/ui/sheet";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ADMIN_QUERY_KEY, fetchAdminPendingCount } from "@/features/admin/api";
import { useAuth } from "@/features/auth/AuthContext";
import { FolderIconSvg } from "@/features/files/FileTypeIcon";
import {
  listPinnedFolders,
  NAVIGATION_QUERY_KEY,
  PINNED_QUERY_KEY,
  reorderPinnedFolders,
  unpinFolder,
} from "@/features/navigation/api";
import { NotificationBell } from "@/features/notifications/NotificationBell";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { QuotaCard } from "@/features/quota/QuotaCard";
import { SearchCommandPalette } from "@/features/search/SearchCommandPalette";
import { useWorkspaceBootstrap } from "@/features/workspace/WorkspaceBootstrapContext";
import { useUploads } from "@/features/uploads/UploadContext";
import {
  discoverFromDataTransfer,
  discoverFromFileList,
  type DirectoryDiscoveryResult,
  type DiscoveryProgress,
} from "@/features/uploads/folderDiscovery";
import type { FolderUploadConfirmPlan } from "@/features/uploads/FolderUploadPreviewDialog";
import { UploadQueuePanel } from "@/features/uploads/UploadQueuePanel";

const UploadDialog = lazy(() =>
  import("@/features/uploads/UploadDialog").then((m) => ({ default: m.UploadDialog }))
);
const FolderUploadPreviewDialog = lazy(() =>
  import("@/features/uploads/FolderUploadPreviewDialog").then((m) => ({
    default: m.FolderUploadPreviewDialog,
  }))
);
const GuestImportBanner = lazy(() =>
  import("@/features/guest/GuestImportBanner").then((m) => ({
    default: m.GuestImportBanner,
  }))
);
import { cancelRoutePrefetch, scheduleRoutePrefetch } from "@/lib/prefetch";
import { toApiClientError } from "@/lib/errors";
import { cn } from "@/lib/utils";

const SIDEBAR_KEY = "obstrix-sidebar-collapsed";

function getHeaderContext(pathname: string): string | null {
  if (pathname.startsWith("/admin/security")) return "Administration / Security";
  if (pathname.startsWith("/admin/users")) return "Administration / Users";
  if (pathname.startsWith("/admin/storage")) return "Administration / Storage";
  if (pathname.startsWith("/admin/transfers")) return "Administration / Transfers";
  if (pathname.startsWith("/admin/audit")) return "Administration / Audit";
  if (pathname.startsWith("/admin/health")) return "Administration / Health";
  if (pathname.startsWith("/admin")) return "Administration";
  return null;
}

function SidebarContent({
  collapsed,
  onToggleCollapse,
  onNavigate,
}: {
  collapsed?: boolean;
  onToggleCollapse?: () => void;
  onNavigate?: () => void;
}) {
  const { user, logout } = useAuth();
  const queryClient = useQueryClient();
  const { hasActiveUploads, items, resumableSessions, setDrawerOpen } = useUploads();
  const [loggingOut, setLoggingOut] = useState(false);
  const [dragPinId, setDragPinId] = useState<string | null>(null);

  const canUseStorage = Boolean(
    user?.userId && user?.emailVerified && user?.approvalStatus === "APPROVED"
  );

  const bootstrap = useWorkspaceBootstrap();
  const { data: pinnedFolders = [] } = useQuery({
    queryKey: PINNED_QUERY_KEY,
    queryFn: listPinnedFolders,
    enabled: canUseStorage && bootstrap.settled,
    refetchOnWindowFocus: false,
    staleTime: 60_000,
  });

  const handleReorderPins = async (nextIds: string[]) => {
    try {
      await reorderPinnedFolders(nextIds);
      await queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const handleMovePin = async (index: number, delta: -1 | 1) => {
    const target = index + delta;
    if (target < 0 || target >= pinnedFolders.length) return;
    const ids = pinnedFolders.map((p) => p.folderId);
    const [moved] = ids.splice(index, 1);
    ids.splice(target, 0, moved);
    await handleReorderPins(ids);
  };

  const handleUnpin = async (folderId: string, name: string) => {
    try {
      await unpinFolder(folderId);
      toast.success(`Unpinned "${name}"`);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ["folders"] }),
      ]);
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const { data: pendingData } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "pending-count"],
    queryFn: fetchAdminPendingCount,
    enabled: user?.role === "ADMIN" && bootstrap.settled,
    staleTime: 60_000,
    refetchInterval: 120_000,
    refetchIntervalInBackground: false,
  });
  const pendingApprovals = pendingData?.pendingCount ?? 0;

  const initials = user?.email ? user.email.slice(0, 2).toUpperCase() : "OB";
  const uploadCount = items.length + (items.length === 0 ? resumableSessions.length : 0);

  const handleLogout = async () => {
    setLoggingOut(true);
    try {
      await logout();
      toast.success("Signed out");
    } finally {
      setLoggingOut(false);
    }
  };

  const navClass = ({ isActive }: { isActive: boolean }) =>
    cn(
      "group relative flex items-center gap-2.5 rounded-lg px-3 py-2 text-[13px] font-medium transition-colors duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent",
      collapsed && "justify-center px-0",
      isActive
        ? "bg-sidebar-active text-sidebar-foreground shadow-subtle"
        : "text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground"
    );

  const renderNavItem = (
    to: string,
    label: string,
    Icon: typeof FolderOpen,
    opts?: { end?: boolean; badge?: number; badgeLabel?: string }
  ) => (
    <NavLink
      to={to}
      end={opts?.end}
      onClick={onNavigate}
      onMouseEnter={() => scheduleRoutePrefetch(to, queryClient)}
      onMouseLeave={() => cancelRoutePrefetch(to)}
      className={navClass}
      title={label}
    >
      {({ isActive }) => (
        <>
          {isActive && !collapsed && (
            <span
              aria-hidden="true"
              className="absolute left-0 top-1.5 bottom-1.5 w-[3px] rounded-r-full bg-brand-turquoise"
            />
          )}
          <Icon
            className={cn(
              "h-[17px] w-[17px] shrink-0 transition-colors",
              isActive
                ? "text-brand-turquoise"
                : "text-sidebar-muted/85 group-hover:text-sidebar-foreground"
            )}
            strokeWidth={1.75}
          />
          {!collapsed && (
            <>
              <span className="flex-1 truncate">{label}</span>
              {typeof opts?.badge === "number" && opts.badge > 0 && (
                <span
                  aria-label={opts.badgeLabel}
                  className="rounded-full bg-brand-coral px-1.5 py-0.5 font-mono text-[10px] font-bold leading-none tabular-nums text-[#09090B]"
                >
                  {opts.badge}
                </span>
              )}
            </>
          )}
        </>
      )}
    </NavLink>
  );

  return (
    <div className="flex h-full flex-col bg-sidebar text-sidebar-foreground">
      {/* Brand header */}
      <div
        className={cn(
          "flex h-15 items-center border-b border-sidebar-border",
          collapsed ? "justify-center px-2" : "justify-between px-4"
        )}
      >
        <ObstrixLogo variant="inverse" showWordmark={!collapsed} size="sm" />
        {onToggleCollapse && !collapsed && (
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            onClick={onToggleCollapse}
            aria-label="Collapse sidebar"
            title="Collapse sidebar"
            className="h-7 w-7 text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
          >
            <PanelLeftClose className="h-4 w-4" strokeWidth={1.75} />
          </Button>
        )}
      </div>

      {/* Navigation groups */}
      <nav className="flex-1 overflow-y-auto px-3 py-4 space-y-5" aria-label="Primary">
        <div className="space-y-0.5">
          {!collapsed && (
            <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
              Workspace
            </p>
          )}
          {renderNavItem("/", "My Files", FolderOpen, { end: true })}
          {renderNavItem("/recent", "Recent", Clock)}
          {renderNavItem("/starred", "Starred", Star)}
          {renderNavItem("/shared-with-me", "Shared with me", Users)}
          {renderNavItem("/activity", "My Activity", Activity)}
          {uploadCount > 0 && (
            <button
              type="button"
              onClick={() => {
                setDrawerOpen(true);
                onNavigate?.();
              }}
              title="Uploads queue"
              className={cn(
                "flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-[13px] font-medium text-sidebar-muted transition-colors duration-150 hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent cursor-pointer",
                collapsed && "justify-center px-0"
              )}
            >
              <UploadCloud
                className={cn(
                  "h-[17px] w-[17px] shrink-0",
                  hasActiveUploads ? "text-brand-turquoise" : "text-sidebar-muted/85"
                )}
                strokeWidth={1.75}
              />
              {!collapsed && (
                <>
                  <span className="flex-1 text-left">Uploads</span>
                  <span className="rounded-full bg-brand-turquoise/20 px-1.5 py-0.5 font-mono text-[10px] font-semibold tabular-nums text-brand-turquoise">
                    {uploadCount}
                  </span>
                </>
              )}
            </button>
          )}
        </div>

        {!collapsed && pinnedFolders.length > 0 && (
          <div className="space-y-1" aria-label="Pinned folders">
            <p className="flex items-center gap-1.5 px-3 pb-1 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
              <Pin className="h-3 w-3" />
              Pinned
            </p>
            <ul className="space-y-0.5">
              {pinnedFolders.map((pf, idx) => (
                <li
                  key={pf.folderId}
                  draggable
                  onDragStart={() => setDragPinId(pf.folderId)}
                  onDragEnd={() => setDragPinId(null)}
                  onDragOver={(e) => e.preventDefault()}
                  onDrop={() => {
                    if (!dragPinId || dragPinId === pf.folderId) return;
                    const ids = pinnedFolders.map((p) => p.folderId);
                    const from = ids.indexOf(dragPinId);
                    const to = ids.indexOf(pf.folderId);
                    if (from < 0 || to < 0) return;
                    const [moved] = ids.splice(from, 1);
                    ids.splice(to, 0, moved);
                    setDragPinId(null);
                    void handleReorderPins(ids);
                  }}
                  className={cn(
                    "group/pin flex items-center gap-1 rounded-lg px-2 py-1 text-[12.5px] transition-colors hover:bg-sidebar-hover",
                    dragPinId === pf.folderId && "opacity-50"
                  )}
                >
                  <NavLink
                    to={`/folders/${pf.folderId}`}
                    onClick={onNavigate}
                    className={({ isActive }) =>
                      cn(
                        "flex min-w-0 flex-1 items-center gap-2 py-0.5",
                        isActive
                          ? "text-sidebar-foreground font-medium"
                          : "text-sidebar-muted hover:text-sidebar-foreground"
                      )
                    }
                  >
                    <FolderIconSvg className="h-4 w-4.5" />
                    <span className="truncate">{pf.displayName}</span>
                  </NavLink>
                  <div className="hidden group-hover/pin:flex focus-within:flex shrink-0 items-center gap-0.5">
                    <button
                      type="button"
                      aria-label={`Move ${pf.displayName} up`}
                      disabled={idx === 0}
                      onClick={() => void handleMovePin(idx, -1)}
                      className="rounded p-0.5 text-sidebar-muted hover:text-sidebar-foreground disabled:opacity-30 cursor-pointer"
                    >
                      <ArrowUp className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      aria-label={`Move ${pf.displayName} down`}
                      disabled={idx === pinnedFolders.length - 1}
                      onClick={() => void handleMovePin(idx, 1)}
                      className="rounded p-0.5 text-sidebar-muted hover:text-sidebar-foreground disabled:opacity-30 cursor-pointer"
                    >
                      <ArrowDown className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      aria-label={`Unpin ${pf.displayName}`}
                      onClick={() => void handleUnpin(pf.folderId, pf.displayName)}
                      className="rounded p-0.5 text-sidebar-muted hover:text-brand-coral cursor-pointer"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </div>
                </li>
              ))}
            </ul>
          </div>
        )}

        <div className="space-y-0.5">
          {!collapsed && (
            <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
              Management
            </p>
          )}
          {renderNavItem("/shares", "Sharing Links", Link2)}
          {renderNavItem("/trash", "Recycle Bin", Trash2)}
          {renderNavItem("/settings/security", "Security", Shield)}
        </div>

        {user?.role === "ADMIN" && (
          <div className="space-y-0.5">
            {!collapsed && (
              <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
                Administration
              </p>
            )}
            {renderNavItem("/admin", "Admin Console", ShieldCheck, {
              badge: pendingApprovals,
              badgeLabel: `${pendingApprovals} pending approvals`,
            })}
          </div>
        )}
      </nav>

      {/* Bottom quota + account footer */}
      <div className="space-y-3 px-3 pb-3.5 pt-3 border-t border-sidebar-border">
        {!collapsed && <QuotaCard />}

        {onToggleCollapse && collapsed && (
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            onClick={onToggleCollapse}
            aria-label="Expand sidebar"
            title="Expand sidebar"
            className="mx-auto flex text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
          >
            <PanelLeftOpen className="h-4 w-4" strokeWidth={1.75} />
          </Button>
        )}

        <div
          className={cn(
            "flex items-center pt-1",
            collapsed ? "justify-center" : "justify-between px-1"
          )}
        >
          {!collapsed && (
            <div className="min-w-0 pr-2">
              <p className="truncate text-[12px] font-medium text-sidebar-foreground">
                {user?.email}
              </p>
              <p className="text-[11px] text-sidebar-muted/85">
                {user?.role === "ADMIN" ? "Administrator" : "Member"}
              </p>
            </div>
          )}
          <div className="flex items-center gap-1 shrink-0">
            {!collapsed && <ThemeToggle variant="sidebar" />}
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <button
                  type="button"
                  aria-label="Account menu"
                  className="inline-flex h-8 w-8 items-center justify-center rounded-full border border-brand-turquoise/45 bg-sidebar-active font-display text-[11px] font-bold text-sidebar-foreground transition-colors hover:border-brand-turquoise focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent cursor-pointer"
                >
                  {initials}
                </button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" side="top">
                <div className="px-2.5 py-1.5 text-xs">
                  <p className="font-medium text-foreground truncate max-w-[200px]">{user?.email}</p>
                  <p className="text-muted-foreground text-[11px]">
                    {user?.role === "ADMIN" ? "Administrator" : "Member"}
                  </p>
                </div>
                <DropdownMenuSeparator />
                <DropdownMenuItem asChild>
                  <NavLink to="/settings/security" onClick={onNavigate} className="cursor-pointer">
                    <Shield className="h-4 w-4" />
                    Security settings
                  </NavLink>
                </DropdownMenuItem>
                <DropdownMenuItem
                  onClick={() => void handleLogout()}
                  disabled={loggingOut}
                  className="text-destructive focus:bg-destructive/10 focus:text-destructive"
                >
                  <LogOut className="h-4 w-4" />
                  Sign out
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </div>
        </div>
      </div>
    </div>
  );
}

export function AppLayout() {
  const { user } = useAuth();
  const { enqueueFolderUpload } = useUploads();
  const { openPreview } = useFilePreview();
  const location = useLocation();
  const navigate = useNavigate();
  const folderMatch = useMatch("/folders/:folderId");
  const currentFolderId = folderMatch?.params.folderId ?? null;
  const isFilesRoute = location.pathname === "/" || location.pathname.startsWith("/folders/");

  const folderInputRef = useRef<HTMLInputElement>(null);
  const scanAbortRef = useRef<AbortController | null>(null);

  const [mobileOpen, setMobileOpen] = useState(false);
  const [uploadOpen, setUploadOpen] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [previewOpen, setPreviewOpen] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [scanProgress, setScanProgress] = useState<DiscoveryProgress | null>(null);
  const [discovery, setDiscovery] = useState<DirectoryDiscoveryResult | null>(null);
  const [destSnapshot, setDestSnapshot] = useState<{ id: string | null; label: string }>({
    id: null,
    label: "My Files",
  });
  const [folderSubmitting, setFolderSubmitting] = useState(false);

  const startFolderScan = async (
    runner: (onProgress: (p: DiscoveryProgress) => void, signal: AbortSignal) => Promise<DirectoryDiscoveryResult>,
    destId: string | null,
    destLabel: string
  ) => {
    scanAbortRef.current?.abort();
    const ctrl = new AbortController();
    scanAbortRef.current = ctrl;
    setDestSnapshot({ id: destId, label: destLabel });
    setDiscovery(null);
    setScanProgress(null);
    setScanning(true);
    setPreviewOpen(true);
    try {
      const result = await runner((p) => setScanProgress(p), ctrl.signal);
      if (ctrl.signal.aborted) return;
      if (result.files.length === 0 && result.folderPaths.length === 0) {
        setPreviewOpen(false);
        toast.info("No files or folders were found to upload.");
        return;
      }
      setDiscovery(result);
    } catch (err) {
      if ((err as { name?: string })?.name === "AbortError") {
        setPreviewOpen(false);
        toast.info("Folder scan cancelled.");
        return;
      }
      setPreviewOpen(false);
      toast.error("Could not read selected folder contents.");
    } finally {
      setScanning(false);
    }
  };

  const handleFolderPicked = (e: ChangeEvent<HTMLInputElement>) => {
    const list = e.target.files;
    if (!list || list.length === 0) return;
    const filesCopy = Array.from(list);
    e.target.value = "";
    const label = currentFolderId ? "Current folder" : "My Files";
    void startFolderScan(
      (onProgress, signal) => discoverFromFileList(filesCopy, onProgress, signal),
      currentFolderId,
      label
    );
  };

  const handleDroppedDataTransfer = (dt: DataTransfer, destId: string | null, destLabel: string) => {
    void startFolderScan(
      (onProgress, signal) => discoverFromDataTransfer(dt, onProgress, signal),
      destId,
      destLabel
    );
  };

  const handleConfirmFolderUpload = async (plan: FolderUploadConfirmPlan) => {
    setFolderSubmitting(true);
    try {
      await enqueueFolderUpload(plan);
      setPreviewOpen(false);
      setDiscovery(null);
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setFolderSubmitting(false);
    }
  };

  const [collapsed, setCollapsed] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem(SIDEBAR_KEY) === "1";
    } catch {
      return false;
    }
  });

  const toggleCollapse = () => {
    setCollapsed((prev) => {
      const next = !prev;
      try {
        window.localStorage.setItem(SIDEBAR_KEY, next ? "1" : "0");
      } catch {
        // ignore storage errors
      }
      return next;
    });
  };

  useEffect(() => {
    const preventNav = (e: globalThis.DragEvent) => {
      if (e.dataTransfer?.types?.includes("Files")) {
        e.preventDefault();
      }
    };
    window.addEventListener("dragover", preventNav);
    window.addEventListener("drop", preventNav);
    return () => {
      window.removeEventListener("dragover", preventNav);
      window.removeEventListener("drop", preventNav);
    };
  }, []);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setSearchOpen((prev) => !prev);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, []);

  const initials = user?.email ? user.email.slice(0, 2).toUpperCase() : "OB";
  const headerContext = getHeaderContext(location.pathname);

  return (
    <div className="flex min-h-screen bg-background">
      {/* Desktop collapsible sidebar */}
      <aside
        className={cn(
          "hidden lg:fixed lg:inset-y-0 lg:flex lg:flex-col lg:border-r lg:border-sidebar-border transition-[width] duration-[220ms] ease-out",
          collapsed ? "lg:w-[72px]" : "lg:w-[248px]"
        )}
      >
        <SidebarContent collapsed={collapsed} onToggleCollapse={toggleCollapse} />
      </aside>

      {/* Mobile navigation drawer */}
      <Sheet open={mobileOpen} onOpenChange={setMobileOpen}>
        <SheetContent
          side="left"
          className="p-0 w-[272px] border-r-sidebar-border bg-sidebar"
          closeClassName="text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
        >
          <SheetTitle className="sr-only">Navigation menu</SheetTitle>
          <SidebarContent onNavigate={() => setMobileOpen(false)} />
        </SheetContent>
      </Sheet>

      <div
        className={cn(
          "flex flex-1 flex-col min-w-0 transition-[padding] duration-[220ms] ease-out",
          collapsed ? "lg:pl-[72px]" : "lg:pl-[248px]"
        )}
      >
        {/* Clean compact top bar — zero duplicate page titles */}
        <header className="sticky top-0 z-30 flex h-14 items-center justify-between gap-3 border-b border-border bg-background/90 px-4 backdrop-blur-md lg:px-8">
          <div className="flex items-center gap-2.5 min-w-0 flex-1">
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="lg:hidden shrink-0"
              onClick={() => setMobileOpen(true)}
              aria-label="Open navigation menu"
            >
              <Menu className="h-5 w-5" strokeWidth={1.75} />
            </Button>
            <span className="lg:hidden shrink-0">
              <ObstrixLogo showWordmark={false} size="sm" />
            </span>

            {headerContext ? (
              <span className="truncate font-mono text-[11.5px] font-medium tracking-wide text-muted-foreground">
                {headerContext}
              </span>
            ) : (
              <>
                <button
                  type="button"
                  onClick={() => setSearchOpen(true)}
                  aria-label="Open global search"
                  className="hidden sm:inline-flex h-8.5 w-full max-w-[300px] items-center justify-between gap-3 rounded-lg border border-border-subtle bg-card px-3 text-[12.5px] text-muted-foreground shadow-subtle transition-colors duration-[120ms] hover:border-border-strong hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
                >
                  <span className="inline-flex items-center gap-2 truncate">
                    <Search className="h-3.5 w-3.5 shrink-0" strokeWidth={1.75} />
                    <span className="truncate">Search files & folders…</span>
                  </span>
                  <kbd className="hidden md:inline-block shrink-0 rounded border border-border-subtle bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                    Ctrl K
                  </kbd>
                </button>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  className="sm:hidden shrink-0"
                  onClick={() => setSearchOpen(true)}
                  aria-label="Search workspace"
                >
                  <Search className="h-4 w-4" strokeWidth={1.75} />
                </Button>
              </>
            )}
          </div>

          <div className="flex items-center gap-2 shrink-0">
            {isFilesRoute && (
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <Button size="sm" aria-label="Upload files or folder" className="h-8.5 gap-1.5 px-3 shadow-subtle">
                    <Upload className="h-3.5 w-3.5" strokeWidth={2} />
                    <span className="hidden sm:inline">Upload</span>
                    <ChevronDown className="h-3 w-3 opacity-80" />
                  </Button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end" className="w-44">
                  <DropdownMenuItem onClick={() => setUploadOpen(true)}>
                    <FileUp className="h-4 w-4 text-muted-foreground" />
                    Upload files
                  </DropdownMenuItem>
                  <DropdownMenuItem onClick={() => folderInputRef.current?.click()}>
                    <FolderUp className="h-4 w-4 text-muted-foreground" />
                    Upload folder
                  </DropdownMenuItem>
                </DropdownMenuContent>
              </DropdownMenu>
            )}

            <NotificationBell />

            <div className="lg:hidden">
              <ThemeToggle />
            </div>

            <span
              className="hidden sm:inline-flex lg:hidden h-7 w-7 items-center justify-center rounded-full border border-brand-turquoise/45 bg-muted font-display text-[10px] font-bold text-foreground"
              title={user?.email}
            >
              {initials}
            </span>
          </div>
        </header>

        <main className="flex-1 w-full px-4 py-6 sm:px-6 lg:px-8">
          <Suspense fallback={null}>
            <GuestImportBanner />
          </Suspense>
          <Outlet
            context={{
              openUploadDialog: () => setUploadOpen(true),
              openFolderPicker: () => folderInputRef.current?.click(),
              handleDroppedDataTransfer,
            }}
          />
        </main>
      </div>

      {/* Hidden directory picker input */}
      <input
        ref={folderInputRef}
        type="file"
        multiple
        webkitdirectory=""
        onChange={handleFolderPicked}
        className="hidden"
        aria-label="Select folder to upload"
      />

      {uploadOpen && (
        <Suspense fallback={null}>
          <UploadDialog open={uploadOpen} onOpenChange={setUploadOpen} />
        </Suspense>
      )}
      {previewOpen && (
        <Suspense fallback={null}>
          <FolderUploadPreviewDialog
            open={previewOpen}
            scanning={scanning}
            scanProgress={scanProgress}
            discovery={discovery}
            initialDestinationFolderId={destSnapshot.id}
            initialDestinationLabel={destSnapshot.label}
            submitting={folderSubmitting}
            onCancelScan={() => {
              scanAbortRef.current?.abort();
              setScanning(false);
              setPreviewOpen(false);
            }}
            onOpenChange={(next) => {
              if (!next && scanning) scanAbortRef.current?.abort();
              setPreviewOpen(next);
            }}
            onConfirm={handleConfirmFolderUpload}
          />
        </Suspense>
      )}
      <SearchCommandPalette
        open={searchOpen}
        onOpenChange={setSearchOpen}
        accountKey={user?.userId ?? "anon"}
        mode="cloud"
        currentFolderId={currentFolderId}
        onSelectResult={(item) => {
          if (item.itemType === "FOLDER") {
            navigate(`/folders/${item.id}`);
          } else {
            openPreview([
              {
                id: item.id,
                displayName: item.displayName,
                contentType: item.contentType,
                sizeBytes: item.sizeBytes ?? 0,
                updatedAt: item.updatedAt ?? undefined,
                sha256: item.sha256 ?? undefined,
                versionId: item.versionId ?? undefined,
                versionNumber: item.versionNumber ?? undefined,
                source: "cloud",
              },
            ]);
          }
        }}
        onOpenLocation={(item) => {
          navigate(item.parentFolderId ? `/folders/${item.parentFolderId}` : "/");
        }}
        onViewAllResults={(q, filters) => {
          navigate("/search", { state: { query: q, filters } });
        }}
      />
      <UploadQueuePanel />
    </div>
  );
}
