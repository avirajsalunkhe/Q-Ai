import type { ReactNode } from "react";
import { BrowserRouter, Link, Route, Routes } from "react-router-dom";
import { AuthProvider, RequireAuth, useAuth } from "@/auth/AuthContext";
import { AppLayout } from "@/components/AppLayout";
import { AccountPage } from "@/pages/AccountPage";
import { AiProvidersPage } from "@/pages/AiProvidersPage";
import { LoginPage } from "@/pages/LoginPage";
import { NetworkAllowlistPage } from "@/pages/NetworkAllowlistPage";
import { OneTimeLinkPage } from "@/pages/OneTimeLinkPage";
import { ProjectDetailPage } from "@/pages/project/ProjectDetailPage";
import { ProjectsPage } from "@/pages/ProjectsPage";
import { RolesPage } from "@/pages/RolesPage";
import { SystemStatusPage } from "@/pages/SystemStatusPage";
import { UsersPage } from "@/pages/UsersPage";
import { AgentsPage } from "@/pages/dashboard/AgentsPage";
import { AnalyticsPage, ReportsPage } from "@/pages/dashboard/AnalyticsPages";
import { ExecutionPage, HistoryPage } from "@/pages/dashboard/ExecutionPages";
import { ExplorerPage } from "@/pages/dashboard/ExplorerPage";
import { LiveLogsPage } from "@/pages/dashboard/LiveLogsPage";
import { MaintenancePage } from "@/pages/dashboard/MaintenancePage";
import { NotificationsPage } from "@/pages/dashboard/NotificationsPage";
import { AdministrationPage, IntegrationsPage, SettingsPage } from "@/pages/dashboard/MiscPages";
import { OverviewPage } from "@/pages/dashboard/OverviewPage";
import { RepositoryPage } from "@/pages/dashboard/RepositoryPage";
import { SchedulesPage } from "@/pages/dashboard/SchedulesPage";
import { ExecutionLimitsPage } from "@/pages/ExecutionLimitsPage";
import { StudioPage } from "@/pages/dashboard/StudioPage";
import { TestCasesPage } from "@/pages/dashboard/TestCasesPage";
import { GenerationPage } from "@/pages/dashboard/GenerationPage";
import { RequirementsPage } from "@/pages/dashboard/RequirementsPage";
import { CoveragePage } from "@/pages/dashboard/CoveragePage";
import { ConfirmProvider } from "@/components/ui/dialog";
import { ToastProvider } from "@/components/ui/toast";
import { ProjectProvider } from "@/project/ProjectContext";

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
        <ToastProvider>
          <ConfirmProvider>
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
                <ProjectProvider>
                  <AppLayout />
                </ProjectProvider>
              </RequireAuth>
            }
          >
            <Route path="/" element={<OverviewPage />} />
            <Route path="/studio" element={<StudioPage />} />
            <Route path="/explorer" element={<ExplorerPage />} />
            <Route path="/test-cases" element={<TestCasesPage />} />
            <Route path="/test-cases/generation" element={<GenerationPage />} />
            <Route path="/test-cases/requirements" element={<RequirementsPage />} />
            <Route path="/test-cases/coverage" element={<CoveragePage />} />
            <Route path="/repository" element={<RepositoryPage />} />
            <Route path="/execution" element={<ExecutionPage />} />
            <Route path="/history" element={<HistoryPage />} />
            <Route path="/maintenance" element={<MaintenancePage />} />
            <Route path="/notifications" element={<NotificationsPage />} />
            <Route path="/reports" element={<ReportsPage />} />
            <Route path="/logs" element={<LiveLogsPage />} />
            <Route path="/agents" element={<AgentsPage />} />
            <Route path="/schedules" element={<SchedulesPage />} />
            <Route path="/analytics" element={<AnalyticsPage />} />
            <Route path="/integrations" element={<IntegrationsPage />} />
            <Route path="/settings" element={<SettingsPage />} />
            <Route path="/admin" element={<AdministrationPage />} />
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
            <Route
              path="/admin/ai"
              element={
                <RequireGlobal permission="ai.provider.manage">
                  <AiProvidersPage />
                </RequireGlobal>
              }
            />
            <Route
              path="/admin/execution"
              element={
                <RequireGlobal permission="execution.limits.manage">
                  <ExecutionLimitsPage />
                </RequireGlobal>
              }
            />
          </Route>
          <Route path="*" element={<NotFoundPage />} />
        </Routes>
          </ConfirmProvider>
        </ToastProvider>
      </AuthProvider>
    </BrowserRouter>
  );
}
