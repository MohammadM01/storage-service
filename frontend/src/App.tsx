import { lazy, Suspense } from "react";
import { Navigate, Route, Routes, BrowserRouter } from "react-router-dom";
import { IS_STANDALONE_DEMO } from "@/lib/runtimeMode";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { toApiClientError } from "@/lib/errors";
import { Toaster } from "sonner";
import { DocumentTitleManager } from "@/components/DocumentTitleManager";
import { ErrorBoundary } from "@/components/ErrorBoundary";
import { ThemeProvider, useTheme } from "@/components/ThemeProvider";
import { Skeleton } from "@/components/ui/skeleton";
import { AuthProvider, useAuth } from "@/features/auth/AuthContext";
import { WorkspaceBootstrapProvider } from "@/features/workspace/WorkspaceBootstrapContext";
import { LoginPage } from "@/features/auth/LoginPage";
import { ProtectedRoute } from "@/features/auth/ProtectedRoute";
import { FileClipboardProvider } from "@/features/files/FileClipboardContext";
import { OperationProgressProvider } from "@/features/files/OperationProgressContext";
import { FilePreviewProvider } from "@/features/preview/FilePreviewContext";
import { UploadProvider } from "@/features/uploads/UploadContext";

// Route-level code splitting: login stays eager so unauthenticated visits never download
// the file manager, upload engine, QR generator, or Recharts bundles.
const RegisterPage = lazy(() =>
  import("@/features/auth/RegisterPage").then((m) => ({ default: m.RegisterPage }))
);
const ForgotPasswordPage = lazy(() =>
  import("@/features/auth/ForgotPasswordPage").then((m) => ({ default: m.ForgotPasswordPage }))
);
const ResetPasswordPage = lazy(() =>
  import("@/features/auth/ResetPasswordPage").then((m) => ({ default: m.ResetPasswordPage }))
);
const RecoverAccountPage = lazy(() =>
  import("@/features/auth/RecoverAccountPage").then((m) => ({ default: m.RecoverAccountPage }))
);
const CheckEmailPage = lazy(() =>
  import("@/features/auth/CheckEmailPage").then((m) => ({ default: m.CheckEmailPage }))
);
const VerifyEmailPage = lazy(() =>
  import("@/features/auth/VerifyEmailPage").then((m) => ({ default: m.VerifyEmailPage }))
);
const PendingApprovalPage = lazy(() =>
  import("@/features/auth/PendingApprovalPage").then((m) => ({ default: m.PendingApprovalPage }))
);
const AppLayout = lazy(() =>
  import("@/layouts/AppLayout").then((m) => ({ default: m.AppLayout }))
);
const FilesPage = lazy(() =>
  import("@/features/files/FilesPage").then((m) => ({ default: m.FilesPage }))
);
const RecentPage = lazy(() =>
  import("@/features/navigation/RecentPage").then((m) => ({ default: m.RecentPage }))
);
const StarredPage = lazy(() =>
  import("@/features/navigation/StarredPage").then((m) => ({ default: m.StarredPage }))
);
const SharedWithMePage = lazy(() =>
  import("@/features/collaboration/SharedWithMePage").then((m) => ({ default: m.SharedWithMePage }))
);
const SharesPage = lazy(() =>
  import("@/features/shares/SharesPage").then((m) => ({ default: m.SharesPage }))
);
const ActivityPage = lazy(() =>
  import("@/features/activity/ActivityPage").then((m) => ({ default: m.ActivityPage }))
);
const TrashPage = lazy(() =>
  import("@/features/files/TrashPage").then((m) => ({ default: m.TrashPage }))
);
const SearchResultsPage = lazy(() =>
  import("@/features/search/SearchResultsPage").then((m) => ({ default: m.SearchResultsPage }))
);
const NotificationsPage = lazy(() =>
  import("@/features/notifications/NotificationsPage").then((m) => ({ default: m.NotificationsPage }))
);
const SecuritySettingsPage = lazy(() =>
  import("@/features/auth/SecuritySettingsPage").then((m) => ({ default: m.SecuritySettingsPage }))
);
const AdminRoute = lazy(() =>
  import("@/features/admin/AdminRoute").then((m) => ({ default: m.AdminRoute }))
);
const AdminLayout = lazy(() =>
  import("@/features/admin/AdminLayout").then((m) => ({ default: m.AdminLayout }))
);
const AdminOverviewPage = lazy(() => import("@/features/admin/AdminOverviewPage"));
const AdminUsersPage = lazy(() => import("@/features/admin/AdminUsersPage"));
const AdminStoragePage = lazy(() => import("@/features/admin/AdminStoragePage"));
const AdminTransfersPage = lazy(() => import("@/features/admin/AdminTransfersPage"));
const AdminAuditPage = lazy(() => import("@/features/admin/AdminAuditPage"));
const AdminHealthPage = lazy(() => import("@/features/admin/AdminHealthPage"));
const AdminSecurityPage = lazy(() => import("@/features/admin/AdminSecurityPage"));
const NotFoundPage = lazy(() =>
  import("@/components/NotFoundPage").then((m) => ({ default: m.NotFoundPage }))
);
const GuestWorkspacePage = lazy(() =>
  import("@/features/guest/GuestWorkspacePage").then((m) => ({ default: m.GuestWorkspacePage }))
);
const PublicSharePage = lazy(() =>
  import("@/features/shares/PublicSharePage").then((m) => ({ default: m.PublicSharePage }))
);

function RouteFallback() {
  return (
    <div className="space-y-4">
      <Skeleton className="h-8 w-44 rounded-lg" />
      <Skeleton className="h-52 rounded-2xl" />
    </div>
  );
}

function ShellFallback() {
  return (
    <div className="flex min-h-screen bg-background">
      <div className="hidden lg:block lg:w-[248px] bg-sidebar border-r border-sidebar-border" />
      <div className="flex-1 p-6 lg:p-8 space-y-5">
        <Skeleton className="h-9 w-56 rounded-lg" />
        <Skeleton className="h-64 rounded-2xl" />
      </div>
    </div>
  );
}

function AuthFallback() {
  return <div className="min-h-screen bg-background" />;
}

const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      retry: (failureCount, error) => {
        const status = toApiClientError(error).status;
        if (status !== undefined && status >= 400 && status < 500 && status !== 429) {
          return false;
        }
        return failureCount < 1;
      },
      refetchOnWindowFocus: false,
      refetchOnReconnect: true,
      staleTime: 30_000,
      gcTime: 5 * 60_000,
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
    <FilePreviewProvider>
      <WorkspaceBootstrapProvider key={`bootstrap-${scopeKey}`}>
        <UploadProvider key={`uploads-${scopeKey}`}>
          <FileClipboardProvider key={`clipboard-${scopeKey}`}>
            <OperationProgressProvider key={`ops-${scopeKey}`}>{children}</OperationProgressProvider>
          </FileClipboardProvider>
        </UploadProvider>
      </WorkspaceBootstrapProvider>
    </FilePreviewProvider>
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
                  {IS_STANDALONE_DEMO ? (
                    <>
                      <Route
                        path="/demo"
                        element={
                          <Suspense fallback={<ShellFallback />}>
                            <GuestWorkspacePage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/demo/*"
                        element={
                          <Suspense fallback={<ShellFallback />}>
                            <GuestWorkspacePage />
                          </Suspense>
                        }
                      />
                      <Route path="*" element={<Navigate to="/demo" replace />} />
                    </>
                  ) : (
                    <>
                  <Route path="/login" element={<LoginPage />} />
                  <Route
                    path="/s/:token"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <PublicSharePage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/demo"
                    element={
                      <Suspense fallback={<ShellFallback />}>
                        <GuestWorkspacePage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/demo/*"
                    element={
                      <Suspense fallback={<ShellFallback />}>
                        <GuestWorkspacePage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/register"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <RegisterPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/forgot-password"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <ForgotPasswordPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/reset-password"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <ResetPasswordPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/recover-account"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <RecoverAccountPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/check-email"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <CheckEmailPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/verify-email"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <VerifyEmailPage />
                      </Suspense>
                    }
                  />
                  <Route
                    path="/pending-approval"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <PendingApprovalPage />
                      </Suspense>
                    }
                  />

                  <Route element={<ProtectedRoute />}>
                    <Route
                      element={
                        <Suspense fallback={<ShellFallback />}>
                          <AppLayout />
                        </Suspense>
                      }
                    >
                      <Route
                        index
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <FilesPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/folders/:folderId"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <FilesPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/recent"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <RecentPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/starred"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <StarredPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/shared-with-me"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <SharedWithMePage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/shared-with-me/folders/:folderId"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <SharedWithMePage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/shares"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <SharesPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/activity"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <ActivityPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/trash"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <TrashPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/search"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <SearchResultsPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/notifications"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <NotificationsPage />
                          </Suspense>
                        }
                      />
                      <Route
                        path="/settings/security"
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <SecuritySettingsPage />
                          </Suspense>
                        }
                      />

                      <Route
                        element={
                          <Suspense fallback={<RouteFallback />}>
                            <AdminRoute />
                          </Suspense>
                        }
                      >
                        <Route
                          path="/admin"
                          element={
                            <Suspense fallback={<RouteFallback />}>
                              <AdminLayout />
                            </Suspense>
                          }
                        >
                          <Route
                            index
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminOverviewPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="users"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminUsersPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="storage"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminStoragePage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="transfers"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminTransfersPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="audit"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminAuditPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="health"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminHealthPage />
                              </Suspense>
                            }
                          />
                          <Route
                            path="security"
                            element={
                              <Suspense fallback={<RouteFallback />}>
                                <AdminSecurityPage />
                              </Suspense>
                            }
                          />
                        </Route>
                      </Route>
                    </Route>
                  </Route>

                  <Route
                    path="*"
                    element={
                      <Suspense fallback={<AuthFallback />}>
                        <NotFoundPage />
                      </Suspense>
                    }
                  />
                    </>
                  )}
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
