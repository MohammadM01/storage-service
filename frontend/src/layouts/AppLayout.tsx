import { useEffect, useRef, useState, type ChangeEvent } from "react";
import { NavLink, Outlet, useLocation, useMatch, useNavigate } from "react-router-dom";
import {
  Activity,
  ArrowDown,
  ArrowUp,
  ChevronDown,
  Clock,
  FileUp,
  Folder,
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
import {
  listPinnedFolders,
  NAVIGATION_QUERY_KEY,
  PINNED_QUERY_KEY,
  reorderPinnedFolders,
  unpinFolder,
} from "@/features/navigation/api";
import { NotificationBell } from "@/features/notifications/NotificationBell";
import { QuotaCard } from "@/features/quota/QuotaCard";
import { useUploads } from "@/features/uploads/UploadContext";
import {
  discoverFromDataTransfer,
  discoverFromFileList,
  type DirectoryDiscoveryResult,
  type DiscoveryProgress,
} from "@/features/uploads/folderDiscovery";
import {
  FolderUploadPreviewDialog,
  type FolderUploadConfirmPlan,
} from "@/features/uploads/FolderUploadPreviewDialog";
import { UploadDialog } from "@/features/uploads/UploadDialog";
import { UploadQueuePanel } from "@/features/uploads/UploadQueuePanel";
import { toApiClientError } from "@/lib/errors";
import { cn } from "@/lib/utils";

const SIDEBAR_KEY = "obstrix-sidebar-collapsed";

function getPageTitle(pathname: string): string {
  if (pathname === "/" || pathname.startsWith("/folders/")) return "My Files";
  if (pathname.startsWith("/recent")) return "Recent";
  if (pathname.startsWith("/starred")) return "Starred";
  if (pathname.startsWith("/shares")) return "Sharing Links";
  if (pathname.startsWith("/activity")) return "My Activity";
  if (pathname.startsWith("/trash")) return "Recycle Bin";
  if (pathname.startsWith("/notifications")) return "Notifications";
  if (pathname.startsWith("/settings/security")) return "Security Settings";
  if (pathname.startsWith("/admin/security")) return "Administration / Security";
  if (pathname.startsWith("/admin/users")) return "Administration / Users";
  if (pathname.startsWith("/admin/storage")) return "Administration / Storage";
  if (pathname.startsWith("/admin/transfers")) return "Administration / Transfers";
  if (pathname.startsWith("/admin/audit")) return "Administration / Audit History";
  if (pathname.startsWith("/admin/health")) return "Administration / System Health";
  if (pathname.startsWith("/admin")) return "Administration / Overview";
  return "OBSTRIX";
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
  const { data: pinnedFolders = [] } = useQuery({
    queryKey: PINNED_QUERY_KEY,
    queryFn: listPinnedFolders,
    enabled: canUseStorage,
    refetchOnWindowFocus: true,
    staleTime: 15_000,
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
    enabled: user?.role === "ADMIN",
    refetchInterval: 30_000,
  });
  const pendingApprovals = pendingData?.pendingCount ?? 0;

  const initials = user?.email ? user.email.slice(0, 2).toUpperCase() : "VT";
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
      "group relative flex items-center gap-2.5 rounded-lg px-3 py-2 text-[13px] font-medium transition-colors duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-muted",
      collapsed && "justify-center px-0",
      isActive
        ? "bg-sidebar-active text-sidebar-foreground shadow-xs"
        : "text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground"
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
            className="h-7 w-7 text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-muted"
          >
            <PanelLeftClose className="h-4 w-4" strokeWidth={1.75} />
          </Button>
        )}
      </div>

      {/* Navigation groups */}
      <nav className="flex-1 overflow-y-auto px-3 py-4 space-y-6" aria-label="Primary">
        <div className="space-y-1">
          {!collapsed && (
            <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/75">
              Workspace
            </p>
          )}
          <NavLink to="/" end onClick={onNavigate} className={navClass} title="My Files">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <FolderOpen className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>My Files</span>}
              </>
            )}
          </NavLink>
          <NavLink to="/recent" onClick={onNavigate} className={navClass} title="Recent">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Clock className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>Recent</span>}
              </>
            )}
          </NavLink>
          <NavLink to="/starred" onClick={onNavigate} className={navClass} title="Starred">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Star className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>Starred</span>}
              </>
            )}
          </NavLink>
          <NavLink to="/activity" onClick={onNavigate} className={navClass} title="My Activity">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Activity className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>My Activity</span>}
              </>
            )}
          </NavLink>
          {uploadCount > 0 && (
            <button
              type="button"
              onClick={() => {
                setDrawerOpen(true);
                onNavigate?.();
              }}
              title="Uploads queue"
              className={cn(
                "flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-[13px] font-medium text-sidebar-muted transition-colors duration-150 hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-muted cursor-pointer",
                collapsed && "justify-center px-0"
              )}
            >
              <UploadCloud
                className={cn("h-4 w-4 shrink-0 text-brand-rose", hasActiveUploads && "text-sidebar-foreground")}
                strokeWidth={1.75}
              />
              {!collapsed && (
                <>
                  <span className="flex-1 text-left">Uploads</span>
                  <span className="rounded-md bg-sidebar-hover px-1.5 py-0.5 text-[11px] font-mono tabular-nums text-sidebar-foreground">
                    {uploadCount}
                  </span>
                </>
              )}
            </button>
          )}
        </div>

        {!collapsed && (
          <div className="space-y-1" aria-label="Pinned folders">
            <p className="flex items-center gap-1.5 px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/75">
              <Pin className="h-3 w-3" />
              Pinned Folders
            </p>
            {pinnedFolders.length === 0 ? (
              <p className="px-3 py-1 text-[11px] text-sidebar-muted/70">No pinned folders</p>
            ) : (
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
                      "group/pin flex items-center gap-1 rounded-lg px-2 py-1 text-[12px] transition-colors hover:bg-sidebar-hover",
                      dragPinId === pf.folderId && "opacity-50"
                    )}
                  >
                    <NavLink
                      to={`/folders/${pf.folderId}`}
                      onClick={onNavigate}
                      className={({ isActive }) =>
                        cn(
                          "flex min-w-0 flex-1 items-center gap-2 py-0.5",
                          isActive ? "text-sidebar-foreground font-medium" : "text-sidebar-muted hover:text-sidebar-foreground"
                        )
                      }
                    >
                      <Folder className="h-3.5 w-3.5 shrink-0 text-brand-rose" />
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
                        className="rounded p-0.5 text-sidebar-muted hover:text-destructive cursor-pointer"
                      >
                        <X className="h-3 w-3" />
                      </button>
                    </div>
                  </li>
                ))}
              </ul>
            )}
          </div>
        )}

        <div className="space-y-1">
          {!collapsed && (
            <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/75">
              Management
            </p>
          )}
          <NavLink to="/shares" onClick={onNavigate} className={navClass} title="Sharing Links">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Link2 className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>Sharing Links</span>}
              </>
            )}
          </NavLink>
          <NavLink to="/trash" onClick={onNavigate} className={navClass} title="Recycle Bin">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Trash2 className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>Recycle Bin</span>}
              </>
            )}
          </NavLink>
          <NavLink to="/settings/security" onClick={onNavigate} className={navClass} title="Security">
            {({ isActive }) => (
              <>
                {isActive && !collapsed && (
                  <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                )}
                <Shield className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                {!collapsed && <span>Security</span>}
              </>
            )}
          </NavLink>
        </div>

        {user?.role === "ADMIN" && (
          <div className="space-y-1">
            {!collapsed && (
              <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/75">
                Administration
              </p>
            )}
            <NavLink to="/admin" onClick={onNavigate} className={navClass} title="Administration">
              {({ isActive }) => (
                <>
                  {isActive && !collapsed && (
                    <span aria-hidden="true" className="absolute left-0 top-2 bottom-2 w-0.5 rounded-r bg-brand-rose" />
                  )}
                  <ShieldCheck className={cn("h-4 w-4 shrink-0", isActive ? "text-sidebar-foreground" : "text-brand-rose")} strokeWidth={1.75} />
                  {!collapsed && (
                    <>
                      <span className="flex-1">Overview</span>
                      {pendingApprovals > 0 && (
                        <span
                          aria-label={`${pendingApprovals} pending approvals`}
                          className="rounded-md bg-brand-rose/25 px-1.5 py-0.5 text-[10px] font-mono font-semibold tabular-nums text-sidebar-foreground"
                        >
                          {pendingApprovals}
                        </span>
                      )}
                    </>
                  )}
                </>
              )}
            </NavLink>
          </div>
        )}
      </nav>

      {/* Integrated bottom quota + account footer */}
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
            className="mx-auto flex text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-muted"
          >
            <PanelLeftOpen className="h-4 w-4" strokeWidth={1.75} />
          </Button>
        )}

        <div
          className={cn(
            "flex items-center border-t border-sidebar-border pt-2.5",
            collapsed ? "justify-center" : "justify-between px-1"
          )}
        >
          {!collapsed && (
            <div className="min-w-0 pr-2">
              <p className="truncate text-xs font-medium text-sidebar-foreground">{user?.email}</p>
              <p className="text-[11px] text-sidebar-muted">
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
                  className="inline-flex h-8 w-8 items-center justify-center rounded-full border border-sidebar-border bg-sidebar-active text-[11px] font-semibold text-sidebar-foreground transition-colors hover:border-brand-rose/60 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-muted cursor-pointer"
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
  const location = useLocation();
  const navigate = useNavigate();
  const folderMatch = useMatch("/folders/:folderId");
  const currentFolderId = folderMatch?.params.folderId ?? null;
  const isFilesRoute = location.pathname === "/" || location.pathname.startsWith("/folders/");

  const folderInputRef = useRef<HTMLInputElement>(null);
  const scanAbortRef = useRef<AbortController | null>(null);

  const [mobileOpen, setMobileOpen] = useState(false);
  const [uploadOpen, setUploadOpen] = useState(false);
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
        if (location.pathname !== "/") {
          navigate("/");
          window.setTimeout(() => {
            document.getElementById("obstrix-file-search")?.focus();
          }, 80);
        } else {
          document.getElementById("obstrix-file-search")?.focus();
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [location.pathname, navigate]);

  const initials = user?.email ? user.email.slice(0, 2).toUpperCase() : "VT";
  const pageTitle = getPageTitle(location.pathname);

  return (
    <div className="flex min-h-screen bg-background">
      {/* Desktop collapsible Deep Burgundy sidebar */}
      <aside
        className={cn(
          "hidden lg:fixed lg:inset-y-0 lg:flex lg:flex-col lg:border-r lg:border-sidebar-border transition-[width] duration-200",
          collapsed ? "lg:w-[68px]" : "lg:w-[244px]"
        )}
      >
        <SidebarContent collapsed={collapsed} onToggleCollapse={toggleCollapse} />
      </aside>

      {/* Mobile navigation drawer */}
      <Sheet open={mobileOpen} onOpenChange={setMobileOpen}>
        <SheetContent
          side="left"
          className="p-0 w-[268px] border-r-sidebar-border bg-sidebar"
          closeClassName="text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-muted"
        >
          <SheetTitle className="sr-only">Navigation menu</SheetTitle>
          <SidebarContent onNavigate={() => setMobileOpen(false)} />
        </SheetContent>
      </Sheet>

      <div
        className={cn(
          "flex flex-1 flex-col min-w-0 transition-[padding] duration-200",
          collapsed ? "lg:pl-[68px]" : "lg:pl-[244px]"
        )}
      >
        {/* Top navigation bar */}
        <header className="sticky top-0 z-30 flex h-15 items-center justify-between gap-3 border-b border-border bg-background/95 px-4 backdrop-blur lg:px-8">
          <div className="flex items-center gap-2.5 min-w-0">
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
            <span className="lg:hidden">
              <ObstrixLogo showWordmark={false} size="sm" />
            </span>
            <span className="truncate text-[13px] font-medium text-muted-foreground">
              {pageTitle}
            </span>
          </div>

          <div className="flex items-center gap-2.5 shrink-0">
            {location.pathname !== "/" && (
              <button
                type="button"
                onClick={() => {
                  navigate("/");
                  window.setTimeout(() => document.getElementById("obstrix-file-search")?.focus(), 80);
                }}
                aria-label="Search files"
                className="hidden sm:inline-flex h-8.5 items-center gap-2 rounded-lg border border-border bg-card px-3 text-xs text-muted-foreground shadow-subtle transition-colors hover:border-border-strong hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
              >
                <Search className="h-3.5 w-3.5" strokeWidth={1.75} />
                <span className="hidden md:inline">Search files…</span>
                <kbd className="rounded border border-border bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                  Ctrl K
                </kbd>
              </button>
            )}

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
              className="hidden sm:inline-flex lg:hidden h-7 w-7 items-center justify-center rounded-full border border-border bg-muted text-[10px] font-semibold text-foreground"
              title={user?.email}
            >
              {initials}
            </span>
          </div>
        </header>

        <main className="flex-1 w-full px-4 py-6 sm:px-6 lg:px-8">
          <Outlet
            context={{
              openUploadDialog: () => setUploadOpen(true),
              openFolderPicker: () => folderInputRef.current?.click(),
              handleDroppedDataTransfer,
            }}
          />
        </main>
      </div>

      {/* Hidden directory picker input (webkitdirectory fallback supported across modern browsers) */}
      <input
        ref={folderInputRef}
        type="file"
        multiple
        webkitdirectory=""
        onChange={handleFolderPicked}
        className="hidden"
        aria-label="Select folder to upload"
      />

      <UploadDialog open={uploadOpen} onOpenChange={setUploadOpen} />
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
      <UploadQueuePanel />
    </div>
  );
}
