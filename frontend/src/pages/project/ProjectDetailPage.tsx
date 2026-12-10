import { useParams, useSearchParams } from "react-router-dom";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { ErrorText } from "@/components/ui/form";
import { PROJECT_TABS, visibleItems, type ProjectTab } from "@/lib/navigation";
import { api } from "@/lib/session";
import type { Project } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { cn } from "@/lib/utils";
import { AiPolicyTab } from "./AiPolicyTab";
import { AuditTab } from "./AuditTab";
import { AuthProfilesTab } from "./AuthProfilesTab";
import { CiTokensTab } from "./CiTokensTab";
import { CredentialsTab } from "./CredentialsTab";
import { EnvironmentsTab } from "./EnvironmentsTab";
import { MembersTab } from "./MembersTab";
import { SettingsTab } from "./SettingsTab";

export interface TabProps {
  project: Project;
  /** The caller's permissions in this project (from the server). */
  can: (permission: string) => boolean;
  onProjectChanged: (project?: Project) => void;
}

export function ProjectDetailPage() {
  const { projectId = "" } = useParams();
  const [search, setSearch] = useSearchParams();
  const project = useLoad(
    () => api.get<Project>(`/api/v1/projects/${projectId}`),
    [projectId],
  );
  const mine = useLoad(
    () =>
      api.get<{ permissions: string[] }>(
        `/api/v1/projects/${projectId}/my-permissions`,
      ),
    [projectId],
  );

  if (project.error) return <ErrorText>{project.error}</ErrorText>;
  if (!project.data || !mine.data)
    return <p className="text-muted text-sm">Loading…</p>;

  const granted = new Set(mine.data.permissions);
  const tabs = visibleItems(PROJECT_TABS, granted);
  const requested = search.get("tab") as ProjectTab | null;
  const active = tabs.find((t) => t.key === requested)?.key ?? tabs[0]?.key;
  const props: TabProps = {
    project: project.data,
    can: (p) => granted.has(p),
    onProjectChanged: () => project.reload(),
  };

  return (
    <>
      <PageTitle title={project.data.name}>
        <Badge tone={project.data.status === "ACTIVE" ? "success" : "neutral"}>
          {project.data.status}
        </Badge>
      </PageTitle>
      <nav
        aria-label="Project sections"
        className="mb-4 flex flex-wrap gap-1 border-b border-border"
      >
        {tabs.map((t) => (
          <button
            key={t.key}
            type="button"
            onClick={() => setSearch({ tab: t.key })}
            className={cn(
              "-mb-px border-b-2 px-3 py-2 text-sm",
              t.key === active
                ? "border-primary font-semibold text-primary"
                : "border-transparent hover:text-primary",
            )}
          >
            {t.label}
          </button>
        ))}
      </nav>
      {active === "settings" && <SettingsTab {...props} />}
      {active === "members" && <MembersTab {...props} />}
      {active === "environments" && <EnvironmentsTab {...props} />}
      {active === "credentials" && <CredentialsTab {...props} />}
      {active === "auth-profiles" && <AuthProfilesTab {...props} />}
      {active === "ai" && <AiPolicyTab {...props} />}
      {active === "ci" && <CiTokensTab {...props} />}
      {active === "audit" && <AuditTab {...props} />}
    </>
  );
}
