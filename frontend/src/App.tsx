import type { ReactNode } from "react";
import { BrowserRouter, Link, Navigate, Route, Routes } from "react-router-dom";
import { AuthProvider, RequireAuth, useAuth } from "@/auth/AuthContext";
import { AppLayout } from "@/components/AppLayout";
import { AccountPage } from "@/pages/AccountPage";
import { LoginPage } from "@/pages/LoginPage";
import { NetworkAllowlistPage } from "@/pages/NetworkAllowlistPage";
import { OneTimeLinkPage } from "@/pages/OneTimeLinkPage";
import { ProjectDetailPage } from "@/pages/project/ProjectDetailPage";
import { ProjectsPage } from "@/pages/ProjectsPage";
import { RolesPage } from "@/pages/RolesPage";
import { SystemStatusPage } from "@/pages/SystemStatusPage";
import { UsersPage } from "@/pages/UsersPage";

function NotFoundPage() {
  return (
    <main className="mx-auto max-w-4xl p-6">
      <h1 className="text-xl font-semibold">Page not found</h1>
      <Link className="text-primary underline" to="/">
        Back to Q-AI
      </Link>
    </main>
  );
}

/** Hides admin pages from users without the global permission. The API enforces the same rule. */
function RequireGlobal({
  permission,
  children,
}: {
  permission: string;
  children: ReactNode;
}) {
  const { hasGlobal } = useAuth();
  if (!hasGlobal(permission)) {
    return (
      <p className="text-muted text-sm">You do not have access to this page.</p>
    );
  }
  return <>{children}</>;
}

export function App() {
  return (
    <BrowserRouter>
      <AuthProvider>
        <Routes>
          <Route path="/login" element={<LoginPage />} />
          <Route
            path="/activate"
            element={<OneTimeLinkPage mode="activate" />}
          />
          <Route
            path="/reset-password"
            element={<OneTimeLinkPage mode="reset" />}
          />
          <Route
            element={
              <RequireAuth>
                <AppLayout />
              </RequireAuth>
            }
          >
            <Route path="/" element={<Navigate to="/projects" replace />} />
            <Route path="/projects" element={<ProjectsPage />} />
            <Route
              path="/projects/:projectId"
              element={<ProjectDetailPage />}
            />
            <Route path="/account" element={<AccountPage />} />
            <Route path="/system" element={<SystemStatusPage />} />
            <Route
              path="/users"
              element={
                <RequireGlobal permission="user.manage">
                  <UsersPage />
                </RequireGlobal>
              }
            />
            <Route
              path="/roles"
              element={
                <RequireGlobal permission="role.manage">
                  <RolesPage />
                </RequireGlobal>
              }
            />
            <Route
              path="/admin/network"
              element={
                <RequireGlobal permission="network.manage">
                  <NetworkAllowlistPage />
                </RequireGlobal>
              }
            />
          </Route>
          <Route path="*" element={<NotFoundPage />} />
        </Routes>
      </AuthProvider>
    </BrowserRouter>
  );
}
