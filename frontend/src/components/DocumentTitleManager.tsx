import { useEffect } from "react";
import { useLocation } from "react-router-dom";
import { useUploads } from "@/features/uploads/UploadContext";

const DEFAULT_TITLE = "OBSTRIX · Private Cloud";

const ROUTE_TITLES: Record<string, string> = {
  "/login": "Sign In · OBSTRIX",
  "/register": "Create Account · OBSTRIX",
  "/forgot-password": "Forgot Password · OBSTRIX",
  "/reset-password": "Reset Password · OBSTRIX",
  "/recover-account": "Recover Account · OBSTRIX",
  "/check-email": "Check Your Email · OBSTRIX",
  "/verify-email": "Verify Email · OBSTRIX",
  "/pending-approval": "Pending Approval · OBSTRIX",
  "/": "My Files · OBSTRIX",
  "/recent": "Recent · OBSTRIX",
  "/starred": "Starred · OBSTRIX",
  "/shared-with-me": "Shared with me · OBSTRIX",
  "/activity": "Activity · OBSTRIX",
  "/shares": "Shared Links · OBSTRIX",
  "/trash": "Recycle Bin · OBSTRIX",
  "/search": "Search · OBSTRIX",
  "/notifications": "Notifications · OBSTRIX",
  "/settings/security": "Security Settings · OBSTRIX",
  "/admin": "Overview · OBSTRIX Admin",
  "/admin/users": "Users · OBSTRIX Admin",
  "/admin/storage": "Storage · OBSTRIX Admin",
  "/admin/transfers": "Transfers · OBSTRIX Admin",
  "/admin/audit": "Audit History · OBSTRIX Admin",
  "/admin/security": "Security · OBSTRIX Admin",
  "/admin/health": "System Health · OBSTRIX Admin",
};

const TRANSFERRING_STATUSES = new Set([
  "queued",
  "hashing",
  "uploading",
  "reconnecting",
  "confirming",
]);

function resolveRouteTitle(pathname: string): string {
  const normalized = pathname.length > 1 ? pathname.replace(/\/+$/, "") : pathname;
  if (normalized === "/demo" || normalized.startsWith("/demo/")) {
    return "Live Demo · OBSTRIX";
  }
  if (normalized.startsWith("/folders/")) {
    return "My Files · OBSTRIX";
  }
  if (normalized.startsWith("/s/")) {
    return "Shared File · OBSTRIX";
  }
  if (normalized.startsWith("/shared-with-me/folders/")) {
    return "Shared Folder · OBSTRIX";
  }
  if (Object.prototype.hasOwnProperty.call(ROUTE_TITLES, normalized)) {
    return ROUTE_TITLES[normalized];
  }
  return "Page Not Found · OBSTRIX";
}

/**
 * Centralized, route-aware browser tab title manager.
 * Displays genuine aggregate byte-weighted upload progress or verification status
 * without exposing filenames, emails, tokens, or other private details.
 */
export function DocumentTitleManager() {
  const { pathname } = useLocation();
  const { items } = useUploads();

  useEffect(() => {
    const activeTransfer = items.filter((it) => TRANSFERRING_STATUSES.has(it.status));
    const verifying = items.some((it) => it.status === "verifying");
    const scanning = items.some((it) => it.status === "scanning");

    let nextTitle = resolveRouteTitle(pathname) || DEFAULT_TITLE;

    if (activeTransfer.length > 0) {
      const totalBytes = activeTransfer.reduce((acc, it) => acc + Math.max(0, it.file.size), 0);
      const uploadedBytes = activeTransfer.reduce(
        (acc, it) => acc + Math.min(Math.max(0, it.uploadedBytes), Math.max(0, it.file.size)),
        0
      );
      const percent =
        totalBytes > 0 ? Math.min(99, Math.max(0, Math.round((uploadedBytes / totalBytes) * 100))) : 0;
      nextTitle = `↑ ${percent}% · OBSTRIX`;
    } else if (verifying) {
      nextTitle = "Verifying · OBSTRIX";
    } else if (scanning) {
      nextTitle = "Scanning · OBSTRIX";
    }

    if (document.title !== nextTitle) {
      document.title = nextTitle;
    }
  }, [pathname, items]);

  return null;
}
