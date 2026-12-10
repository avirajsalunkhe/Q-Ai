import { useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { DataTable, Pagination } from "@/components/ui/data-table";
import { formatDateTime, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { Page, ScheduleSummary } from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { ProjectGate, query } from "./common";

export function SchedulesPage() {
  return (
    <ProjectGate permission="schedule.read">
      {(p) => <Schedules projectId={p.id} />}
    </ProjectGate>
  );
}

function Schedules({ projectId }: { projectId: string }) {
  const [page, setPage] = useState(0);
  const schedules = useLoad(
    () =>
      api.get<Page<ScheduleSummary>>(
        `/api/v1/projects/${projectId}/schedules${query({ page, size: 25 })}`,
      ),
    [projectId, page],
  );
  return (
    <>
      <PageTitle
        title="Schedules"
        description="Recurring executions of published test suites."
      />
      <DataTable
        caption="Schedules"
        rows={schedules.data?.items ?? null}
        loading={schedules.loading}
        error={schedules.error}
        rowKey={(s) => s.id}
        empty={{
          title: "No schedules",
          description:
            "Schedules run published suites on a cron expression once the scheduler is enabled.",
        }}
        columns={[
          {
            key: "name",
            header: "Name",
            sortValue: (s) => s.name,
            render: (s) => s.name,
          },
          {
            key: "cron",
            header: "Cron",
            render: (s) => <code className="text-xs">{s.cronExpression}</code>,
          },
          { key: "tz", header: "Time zone", render: (s) => s.timezone },
          {
            key: "enabled",
            header: "Enabled",
            render: (s) => (
              <Badge tone={s.enabled ? "success" : "neutral"}>
                {s.enabled ? "Enabled" : "Disabled"}
              </Badge>
            ),
          },
          {
            key: "next",
            header: "Next run",
            render: (s) => (s.nextRunAt ? formatDateTime(s.nextRunAt) : "—"),
          },
          {
            key: "last",
            header: "Last run",
            render: (s) => relativeTime(s.lastRunAt),
          },
        ]}
        footer={
          schedules.data && (
            <Pagination
              page={schedules.data.page}
              size={schedules.data.size}
              total={schedules.data.total}
              onPage={setPage}
            />
          )
        }
      />
    </>
  );
}
