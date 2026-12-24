import { lazy, Suspense } from "react";
import { BrowserRouter, Route, Routes } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { Toaster } from "sonner";
import { DocumentTitleManager } from "@/components/DocumentTitleManager";
import { ErrorBoundary } from "@/components/ErrorBoundary";
import { NotFoundPage } from "@/components/NotFoundPage";
import { ThemeProvider, useTheme } from "@/components/ThemeProvider";
import { Skeleton } from "@/components/ui/skeleton";
import { ActivityPage } from "@/features/activity/ActivityPage";
import { AdminLayout } from "@/features/admin/AdminLayout";
import { AdminRoute } from "@/features/admin/AdminRoute";
import { AuthProvider, useAuth } from "@/features/auth/AuthContext";
import { CheckEmailPage } from "@/features/auth/CheckEmailPage";
import { ForgotPasswordPage } from "@/features/auth/ForgotPasswordPage";
import { LoginPage } from "@/features/auth/LoginPage";
import { PendingApprovalPage } from "@/features/auth/PendingApprovalPage";
import { ProtectedRoute } from "@/features/auth/ProtectedRoute";
import { RecoverAccountPage } from "@/features/auth/RecoverAccountPage";
import { RegisterPage } from "@/features/auth/RegisterPage";
import { ResetPasswordPage } from "@/features/auth/ResetPasswordPage";
import { SecuritySettingsPage } from "@/features/auth/SecuritySettingsPage";
import { VerifyEmailPage } from "@/features/auth/VerifyEmailPage";
import { FileClipboardProvider } from "@/features/files/FileClipboardContext";
import { FilesPage } from "@/features/files/FilesPage";
import { OperationProgressProvider } from "@/features/files/OperationProgressContext";
import { TrashPage } from "@/features/files/TrashPage";
import { RecentPage } from "@/features/navigation/RecentPage";
import { StarredPage } from "@/features/navigation/StarredPage";
import { NotificationsPage } from "@/features/notifications/NotificationsPage";
import { SharesPage } from "@/features/shares/SharesPage";
import { UploadProvider } from "@/features/uploads/UploadContext";
import { AppLayout } from "@/layouts/AppLayout";

// Lazy-load chart-heavy admin pages so standard users never download Recharts.
const AdminOverviewPage = lazy(() => import("@/features/admin/AdminOverviewPage"));
const AdminUsersPage = lazy(() => import("@/features/admin/AdminUsersPage"));
const AdminStoragePage = lazy(() => import("@/features/admin/AdminStoragePage"));
const AdminTransfersPage = lazy(() => import("@/features/admin/AdminTransfersPage"));
const AdminAuditPage = lazy(() => import("@/features/admin/AdminAuditPage"));
const AdminHealthPage = lazy(() => import("@/features/admin/AdminHealthPage"));
const AdminSecurityPage = lazy(() => import("@/features/admin/AdminSecurityPage"));

function AdminFallback() {
  return (
    <div className="space-y-4">
      <Skeleton className="h-9 w-48" />
      <Skeleton className="h-64 rounded-xl" />
    </div>
  );
}

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      retry: 1,
      refetchOnWindowFocus: false,
      staleTime: 10_000,
    },
    mutations: {
      // Never blindly retry state-changing requests.
      retry: false,
    },
  },
});

function ThemedToaster() {
  const { theme } = useTheme();
  return <Toaster position="bottom-center" richColors theme={theme} closeButton />;
}

function ScopedUploadProvider({ children }: { children: React.ReactNode }) {
  const { user } = useAuth();
  const scopeKey = user?.userId ?? "anon";
  return (
    <UploadProvider key={`uploads-${scopeKey}`}>
      <FileClipboardProvider key={`clipboard-${scopeKey}`}>
        <OperationProgressProvider key={`ops-${scopeKey}`}>{children}</OperationProgressProvider>
      </FileClipboardProvider>
    </UploadProvider>
  );
}

export default function App() {
  return (
    <ErrorBoundary>
      <ThemeProvider>
        <QueryClientProvider client={queryClient}>
          <BrowserRouter>
            <AuthProvider>
              <ScopedUploadProvider>
                <Routes>
                  <Route path="/login" element={<LoginPage />} />
                  <Route path="/register" element={<RegisterPage />} />
                  <Route path="/forgot-password" element={<ForgotPasswordPage />} />
                  <Route path="/reset-password" element={<ResetPasswordPage />} />
                  <Route path="/recover-account" element={<RecoverAccountPage />} />
                  <Route path="/check-email" element={<CheckEmailPage />} />
                  <Route path="/verify-email" element={<VerifyEmailPage />} />
                  <Route path="/pending-approval" element={<PendingApprovalPage />} />

                  <Route element={<ProtectedRoute />}>
                    <Route element={<AppLayout />}>
                      <Route index element={<FilesPage />} />
                      <Route path="/folders/:folderId" element={<FilesPage />} />
                      <Route path="/recent" element={<RecentPage />} />
                      <Route path="/starred" element={<StarredPage />} />
                      <Route path="/shares" element={<SharesPage />} />
                      <Route path="/activity" element={<ActivityPage />} />
                      <Route path="/trash" element={<TrashPage />} />
                      <Route path="/notifications" element={<NotificationsPage />} />
                      <Route path="/settings/security" element={<SecuritySettingsPage />} />

                      <Route element={<AdminRoute />}>
                        <Route path="/admin" element={<AdminLayout />}>
                          <Route
                            index
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminOverviewPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="users"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminUsersPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="storage"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminStoragePage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="transfers"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminTransfersPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="audit"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminAuditPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="health"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminHealthPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="security"
                            element={
                              <Suspense fallback={<AdminFallback />}>
                                <AdminSecurityPage />
                              </Suspense>
                            }
                          />
                        </Route>
                      </Route>
                    </Route>
                  </Route>

                  <Route path="*" element={<NotFoundPage />} />
                </Routes>
                <DocumentTitleManager />
                <ThemedToaster />
              </ScopedUploadProvider>
            </AuthProvider>
          </BrowserRouter>
        </QueryClientProvider>
      </ThemeProvider>
    </ErrorBoundary>
  );
}
