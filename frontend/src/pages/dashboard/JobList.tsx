import { useState } from "react";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { Unavailable } from "@/components/ui/empty-state";
import { formatDateTime, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { Page, ProjectJob } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { JobStateBadge, query } from "./common";

const SIZE = 10;

/** Paged list of the project's jobs (newest first), optionally one family (exploration, execution, …). */
export function JobList({
  projectId,
  family,
  selectedId,
  onSelect,
  refreshKey,
  emptyText,
}: {
  projectId: string;
  family?: string;
  selectedId?: string | null;
  onSelect?: (job: ProjectJob) => void;
  refreshKey?: number;
  emptyText: string;
}) {
  const [page, setPage] = useState(0);
  const jobs = useLoad(
    () =>
      api.get<Page<ProjectJob>>(
        `/api/v1/projects/${projectId}/jobs${query({ family, page, size: SIZE })}`,
      ),
    [projectId, family, page, refreshKey],
  );
  return (
    <DataTable
      caption="Jobs"
      rows={jobs.data?.items ?? null}
      loading={jobs.loading}
      error={jobs.error}
      rowKey={(j) => j.job.id}
      selectedKey={selectedId}
      onRowClick={onSelect}
      empty={{ title: "No jobs yet", description: emptyText }}
      columns={[
        {
          key: "type",
          header: "Type",
          render: (j) => (
            <span className="font-mono text-xs">{j.job.type}</span>
          ),
        },
        {
          key: "state",
          header: "State",
          render: (j) => <JobStateBadge state={j.job.state} />,
        },
        {
          key: "worker",
          header: "Worker",
          render: (j) =>
            j.workerAvailable ? (
              <span className="text-xs text-success">Available</span>
            ) : (
              <Unavailable reason="no worker handles this job type yet" />
            ),
        },
        {
          key: "created",
          header: "Created",
          sortValue: (j) => j.job.createdAt,
          render: (j) => (
            <span title={formatDateTime(j.job.createdAt)}>
              {relativeTime(j.job.createdAt)}
            </span>
          ),
        },
        {
          key: "attempt",
          header: "Attempt",
          render: (j) => `${j.job.attempt}/${j.job.maxAttempts}`,
        },
      ]}
      footer={
        jobs.data && (
          <Pagination
            page={jobs.data.page}
            size={jobs.data.size}
            total={jobs.data.total}
            onPage={setPage}
          />
        )
      }
    />
  );
}
