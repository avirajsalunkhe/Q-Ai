import { useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Select } from "@/components/ui/form";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { ManifestSummary, Page, TestScriptSummary } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { ProjectGate, query, Section } from "./common";

export function RepositoryPage() {
  return (
    <ProjectGate permission="script.read">
      {(p) => <Repository projectId={p.id} />}
    </ProjectGate>
  );
}

const STATUS_TONE = {
  DRAFT: "neutral",
  ACTIVE: "success",
  QUARANTINED: "warning",
  DEPRECATED: "neutral",
} as const;

function Repository({ projectId }: { projectId: string }) {
  const [status, setStatus] = useState("");
  const [page, setPage] = useState(0);
  const [mPage, setMPage] = useState(0);
  const scripts = useLoad(
    () =>
      api.get<Page<TestScriptSummary>>(
        `/api/v1/projects/${projectId}/test-scripts${query({ status, page, size: 25 })}`,
      ),
    [projectId, status, page],
  );
  const manifests = useLoad(
    () =>
      api.get<Page<ManifestSummary>>(
        `/api/v1/projects/${projectId}/repository/manifests${query({ page: mPage, size: 10 })}`,
      ),
    [projectId, mPage],
  );

  return (
    <>
      <PageTitle
        title="Test repository"
        description="Versioned test scripts and the published manifests that executions run."
      >
        <Select
          aria-label="Script status"
          value={status}
          onChange={(e) => {
            setPage(0);
            setStatus(e.target.value);
          }}
        >
          <option value="">All statuses</option>
          {["DRAFT", "ACTIVE", "QUARANTINED", "DEPRECATED"].map((s) => (
            <option key={s} value={s}>
              {humanize(s)}
            </option>
          ))}
        </Select>
      </PageTitle>
      <div className="space-y-4">
        <Section title="Scripts">
          <DataTable
            caption="Test scripts"
            rows={scripts.data?.items ?? null}
            loading={scripts.loading}
            error={scripts.error}
            rowKey={(s) => s.id}
            empty={{
              title: "No scripts",
              description:
                "Scripts are generated and validated from test cases.",
            }}
            columns={[
              {
                key: "path",
                header: "Path",
                sortValue: (s) => s.path,
                render: (s) => (
                  <span className="font-mono text-xs break-all">{s.path}</span>
                ),
              },
              {
                key: "fw",
                header: "Framework",
                render: (s) => `${s.framework} · ${s.language}`,
              },
              {
                key: "status",
                header: "Status",
                render: (s) => (
                  <Badge tone={STATUS_TONE[s.status]}>
                    {humanize(s.status)}
                  </Badge>
                ),
              },
              {
                key: "version",
                header: "Version",
                render: (s) => `v${s.currentVersion}`,
              },
              {
                key: "updated",
                header: "Updated",
                sortValue: (s) => s.updatedAt,
                render: (s) => (
                  <span title={formatDateTime(s.updatedAt)}>
                    {relativeTime(s.updatedAt)}
                  </span>
                ),
              },
            ]}
            footer={
              scripts.data && (
                <Pagination
                  page={scripts.data.page}
                  size={scripts.data.size}
                  total={scripts.data.total}
                  onPage={setPage}
                />
              )
            }
          />
        </Section>
        <Section title="Published manifests">
          <DataTable
            caption="Repository manifests"
            rows={manifests.data?.items ?? null}
            loading={manifests.loading}
            error={manifests.error}
            rowKey={(m) => m.id}
            empty={{
              title: "Nothing published yet",
              description:
                "Publishing creates an immutable manifest of script versions.",
            }}
            columns={[
              {
                key: "v",
                header: "Manifest",
                render: (m) => `#${m.manifestVersion}`,
              },
              { key: "n", header: "Scripts", render: (m) => m.scriptCount },
              {
                key: "c",
                header: "Published",
                render: (m) => formatDateTime(m.createdAt),
              },
            ]}
            footer={
              manifests.data && (
                <Pagination
                  page={manifests.data.page}
                  size={manifests.data.size}
                  total={manifests.data.total}
                  onPage={setMPage}
                />
              )
            }
          />
        </Section>
      </div>
    </>
  );
}
