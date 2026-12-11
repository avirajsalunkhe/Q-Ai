import { useState } from "react";
import { Link } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable } from "@/components/ui/data-table";
import { EmptyState } from "@/components/ui/empty-state";
import { ADMIN_ITEMS, visibleItems } from "@/lib/navigation";
import { api } from "@/lib/session";
import { saveTheme, storedTheme, type ThemeChoice } from "@/lib/theme";
import type { Credential } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, Section } from "./common";

/** Integrations: shows only what is really configured; everything else is labelled as not available. */
export function IntegrationsPage() {
  return (
    <ProjectGate permission="project.read">
      {(p) => <Integrations projectId={p.id} />}
    </ProjectGate>
  );
}

const NOT_AVAILABLE = [
  {
    name: "Issue trackers (Jira, Azure Boards)",
    detail: "Defect filing from failed results",
  },
  {
    name: "Chat notifications (Slack, Teams)",
    detail: "Run summaries and failure alerts",
  },
];

function Integrations({ projectId }: { projectId: string }) {
  const { can } = useProject();
  const canRead = can("credential.read");
  const creds = useLoad(
    () =>
      canRead
        ? api.get<Credential[]>(`/api/v1/projects/${projectId}/credentials`)
        : Promise.resolve(null),
    [projectId, canRead],
  );
  const providers = (creds.data ?? []).filter(
    (c) => c.kind === "API_KEY" && c.provider,
  );
  return (
    <>
      <PageTitle title="Integrations" />
      <div className="space-y-4">
        <Section title="AI providers">
          {!canRead ? (
            <p className="text-sm text-muted">
              Viewing provider keys needs the credential.read permission.
            </p>
          ) : (
            <DataTable
              caption="AI provider keys"
              rows={creds.data ? providers : null}
              loading={creds.loading}
              error={creds.error}
              rowKey={(c) => c.id}
              empty={{
                title: "No AI provider configured",
                description: (
                  <>
                    Add an API key credential with a provider in the
                    project&apos;s{" "}
                    <Link
                      className="text-primary underline"
                      to={`/projects/${projectId}?tab=credentials`}
                    >
                      credentials
                    </Link>
                    .
                  </>
                ),
              }}
              columns={[
                {
                  key: "provider",
                  header: "Provider",
                  render: (c) => c.provider,
                },
                { key: "name", header: "Credential", render: (c) => c.name },
                {
                  key: "secret",
                  header: "Key",
                  render: (c) => (
                    <code className="text-xs">{c.maskedSecret}</code>
                  ),
                },
                {
                  key: "status",
                  header: "Status",
                  render: (c) => (
                    <Badge tone={c.status === "ACTIVE" ? "success" : "neutral"}>
                      {c.status}
                    </Badge>
                  ),
                },
              ]}
            />
          )}
        </Section>
        <Section title="Pipelines and notifications">
          <ul className="divide-y divide-border text-sm">
            <li className="flex items-center justify-between gap-2 py-2">
              <span>
                <span className="font-medium">CI/CD</span>
                <span className="block text-xs text-muted">
                  Pipelines start runs, poll results and apply the quality gate
                  with a project CI token (docs/CI.md)
                </span>
              </span>
              <Link
                className="text-primary underline"
                to={`/projects/${projectId}?tab=ci`}
              >
                CI tokens
              </Link>
            </li>
            <li className="flex items-center justify-between gap-2 py-2">
              <span>
                <span className="font-medium">E-mail and webhooks</span>
                <span className="block text-xs text-muted">
                  Notification channels; e-mail needs an SMTP server configured
                  by the administrator
                </span>
              </span>
              <Link className="text-primary underline" to="/notifications">
                Notifications
              </Link>
            </li>
          </ul>
        </Section>
        <Section title="Other integrations">
          <ul className="divide-y divide-border text-sm">
            {NOT_AVAILABLE.map((i) => (
              <li
                key={i.name}
                className="flex items-center justify-between gap-2 py-2"
              >
                <span>
                  <span className="font-medium">{i.name}</span>
                  <span className="block text-xs text-muted">{i.detail}</span>
                </span>
                <Badge>Not available yet</Badge>
              </li>
            ))}
          </ul>
        </Section>
      </div>
    </>
  );
}

export function SettingsPage() {
  const { project, can } = useProject();
  const [theme, setTheme] = useState<ThemeChoice>(() => storedTheme());
  return (
    <>
      <PageTitle title="Settings" />
      <div className="grid gap-4 md:grid-cols-2">
        <Section title="Appearance">
          <fieldset className="space-y-2 text-sm">
            <legend className="sr-only">Theme</legend>
            {(["light", "dark", "system"] as const).map((t) => (
              <label key={t} className="flex items-center gap-2">
                <input
                  type="radio"
                  name="theme"
                  checked={theme === t}
                  onChange={() => {
                    setTheme(t);
                    saveTheme(t);
                  }}
                />
                {t === "system"
                  ? "Follow the operating system"
                  : t === "light"
                    ? "Light"
                    : "Dark"}
              </label>
            ))}
          </fieldset>
          <p className="mt-2 text-xs text-muted">
            Stored in this browser only.
          </p>
        </Section>
        <Section title="Account">
          <Link className="text-sm text-primary underline" to="/account">
            Profile, password and sessions
          </Link>
        </Section>
        <Section title="Project">
          {project ? (
            <div className="space-y-1 text-sm">
              <p>
                <span className="font-medium">{project.name}</span>{" "}
                <span className="text-muted">({project.key})</span>
              </p>
              {can("project.read") && (
                <Link
                  className="text-primary underline"
                  to={`/projects/${project.id}`}
                >
                  Policies, environments, members and credentials
                </Link>
              )}
            </div>
          ) : (
            <EmptyState title="No project selected" />
          )}
        </Section>
      </div>
    </>
  );
}

export function AdministrationPage() {
  const { globalPermissions } = useAuth();
  const items = visibleItems(ADMIN_ITEMS, globalPermissions);
  return (
    <>
      <PageTitle title="Administration" />
      <ul className="grid gap-3 sm:grid-cols-2">
        {items.map((i) => (
          <li key={i.to}>
            <Link
              to={i.to}
              className="block rounded-lg border border-border bg-card p-4 text-sm font-medium hover:border-primary focus-visible:outline-2 focus-visible:outline-primary"
            >
              {i.label}
            </Link>
          </li>
        ))}
      </ul>
    </>
  );
}
