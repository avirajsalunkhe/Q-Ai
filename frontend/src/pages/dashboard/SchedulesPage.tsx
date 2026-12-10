import { useEffect, useState } from "react";
import { Plus } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Modal, useConfirm } from "@/components/ui/dialog";
import { DataTable, Pagination } from "@/components/ui/data-table";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Select,
  Textarea,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import {
  DEVICES,
  ENGINE_LABEL,
  ENGINES,
  listLabel,
  selectionFor,
  START_MODES,
  type BrowserTarget,
  type Device,
  type Engine,
  type ExecutionMode,
  type ScheduleInput,
  type ScheduleView,
} from "@/lib/executions";
import { formatDateTime, humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import type { Environment, Page, ScheduleSummary } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, query } from "./common";

export function SchedulesPage() {
  return (
    <ProjectGate permission="schedule.read">
      {(p) => <Schedules projectId={p.id} />}
    </ProjectGate>
  );
}

function Schedules({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const canManage =
    permissions.has("schedule.manage") && permissions.has("execution.run");
  const notify = useToast();
  const confirm = useConfirm();
  const action = useAction();
  const [page, setPage] = useState(0);
  const [editing, setEditing] = useState<ScheduleView | "new" | null>(null);
  const base = `/api/v1/projects/${projectId}/schedules`;
  const schedules = useLoad(
    () => api.get<Page<ScheduleSummary>>(`${base}${query({ page, size: 25 })}`),
    [projectId, page],
  );
  const open = (s: ScheduleSummary) =>
    action.run(async () =>
      setEditing(await api.get<ScheduleView>(`${base}/${s.id}`)),
    );
  const remove = async (s: ScheduleSummary) => {
    if (
      !(await confirm({
        title: `Delete schedule "${s.name}"?`,
        message: "Runs it already started are kept in the execution history.",
        confirmLabel: "Delete",
        destructive: true,
      }))
    )
      return;
    if (await action.run(() => api.del(`${base}/${s.id}`))) {
      notify("success", "Schedule deleted");
      schedules.reload();
    }
  };
  return (
    <>
      <PageTitle
        title="Schedules"
        description="Recurring runs of the published repository: cron in a time zone, at most one run every 5 minutes, one run per occurrence."
      >
        {canManage && (
          <Button onClick={() => setEditing("new")}>
            <Plus className="size-4" aria-hidden /> New schedule
          </Button>
        )}
      </PageTitle>
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="Schedules"
        rows={schedules.data?.items ?? null}
        loading={schedules.loading}
        error={schedules.error}
        rowKey={(s) => s.id}
        onRowClick={canManage ? (s) => void open(s) : undefined}
        empty={{
          title: "No schedules",
          description: "Schedules start runs on a cron expression.",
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
                {s.enabled ? "Enabled" : "Paused"}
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
          {
            key: "actions",
            header: "",
            render: (s) =>
              canManage ? (
                <Button
                  size="sm"
                  variant="ghost"
                  onClick={(e) => {
                    e.stopPropagation();
                    void remove(s);
                  }}
                >
                  Delete
                </Button>
              ) : null,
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
      <ScheduleDialog
        projectId={projectId}
        editing={editing}
        onClose={() => setEditing(null)}
        onSaved={() => {
          setEditing(null);
          schedules.reload();
        }}
      />
    </>
  );
}

interface Form {
  name: string;
  environmentId: string;
  cronExpression: string;
  timezone: string;
  enabled: boolean;
  mode: ExecutionMode;
  list: string;
  targets: BrowserTarget[];
  retries: string;
}

function initial(s: ScheduleView | "new" | null): Form {
  if (s && s !== "new") {
    const sel = s.selection;
    const list = [
      ...(sel.caseIds ?? []),
      ...(sel.scriptIds ?? []),
      ...(sel.moduleIds ?? []),
      ...(sel.categories ?? []),
      ...(sel.tags ?? []),
    ].join(", ");
    return {
      name: s.name,
      environmentId: s.environmentId,
      cronExpression: s.cronExpression,
      timezone: s.timezone,
      enabled: s.enabled,
      mode: sel.mode,
      list,
      targets: s.config?.browsers ?? [
        { engine: "CHROMIUM", device: "DESKTOP" },
      ],
      retries: String(s.config?.retries ?? 1),
    };
  }
  return {
    name: "",
    environmentId: "",
    cronExpression: "0 2 * * *",
    timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC",
    enabled: true,
    mode: "REGRESSION",
    list: "",
    targets: [{ engine: "CHROMIUM", device: "DESKTOP" }],
    retries: "1",
  };
}

function ScheduleDialog({
  projectId,
  editing,
  onClose,
  onSaved,
}: {
  projectId: string;
  editing: ScheduleView | "new" | null;
  onClose: () => void;
  onSaved: () => void;
}) {
  const notify = useToast();
  const action = useAction();
  const [f, setF] = useState<Form>(() => initial(editing));
  useEffect(() => setF(initial(editing)), [editing]);
  const envs = useLoad(
    () =>
      editing
        ? api.get<Environment[]>(`/api/v1/projects/${projectId}/environments`)
        : Promise.resolve(null),
    [projectId, editing !== null],
  );
  useEffect(() => {
    const first = envs.data?.find((e) => e.isDefault) ?? envs.data?.[0];
    if (!f.environmentId && first)
      setF((x) => ({ ...x, environmentId: first.id }));
  }, [envs.data, f.environmentId]);
  const set = <K extends keyof Form>(k: K, v: Form[K]) =>
    setF((x) => ({ ...x, [k]: v }));
  const has = (e: Engine, d: Device) =>
    f.targets.some((t) => t.engine === e && t.device === d);
  const label = listLabel(f.mode);
  const save = () =>
    action.run(async () => {
      const body: ScheduleInput = {
        name: f.name.trim(),
        environmentId: f.environmentId,
        cronExpression: f.cronExpression.trim(),
        timezone: f.timezone.trim(),
        enabled: f.enabled,
        selection: selectionFor(f.mode, f.list),
        config: { browsers: f.targets, retries: Number(f.retries) },
      };
      const base = `/api/v1/projects/${projectId}/schedules`;
      if (editing && editing !== "new")
        await api.put(`${base}/${editing.id}`, body);
      else await api.post(base, body);
      notify("success", "Schedule saved");
      onSaved();
    });
  return (
    <Modal
      open={editing !== null}
      title={editing === "new" ? "New schedule" : "Edit schedule"}
      onClose={onClose}
      wide
    >
      <form
        className="space-y-4"
        onSubmit={(e) => {
          e.preventDefault();
          void save();
        }}
      >
        <div className="grid gap-3 sm:grid-cols-2">
          <Field label="Name">
            <Input
              value={f.name}
              onChange={(e) => set("name", e.target.value)}
              required
              maxLength={200}
            />
          </Field>
          <Field label="Environment">
            <Select
              value={f.environmentId}
              onChange={(e) => set("environmentId", e.target.value)}
              required
            >
              {(envs.data ?? []).map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name}
                </option>
              ))}
            </Select>
          </Field>
          <Field
            label="Cron"
            hint="minute hour day month weekday, e.g. 0 2 * * 1-5 (02:00 on weekdays)"
          >
            <Input
              value={f.cronExpression}
              onChange={(e) => set("cronExpression", e.target.value)}
              required
              className="font-mono"
            />
          </Field>
          <Field label="Time zone" hint="IANA name, e.g. Europe/Berlin">
            <Input
              value={f.timezone}
              onChange={(e) => set("timezone", e.target.value)}
              required
            />
          </Field>
          <Field label="What to run">
            <Select
              value={f.mode}
              onChange={(e) => set("mode", e.target.value as ExecutionMode)}
            >
              {START_MODES.map((m) => (
                <option key={m} value={m}>
                  {humanize(m)}
                </option>
              ))}
            </Select>
          </Field>
          <Field label="Retries">
            <Input
              type="number"
              min={0}
              value={f.retries}
              onChange={(e) => set("retries", e.target.value)}
            />
          </Field>
        </div>
        {label && (
          <Field label={label}>
            <Textarea
              value={f.list}
              onChange={(e) => set("list", e.target.value)}
              rows={2}
            />
          </Field>
        )}
        <fieldset>
          <legend className="mb-1 text-sm font-medium">Browsers</legend>
          <div className="flex flex-wrap gap-x-4 gap-y-1">
            {ENGINES.flatMap((e) =>
              DEVICES.map((d) => (
                <Checkbox
                  key={`${e}-${d}`}
                  label={`${ENGINE_LABEL[e]} · ${humanize(d)}`}
                  checked={has(e, d)}
                  onChange={() =>
                    set(
                      "targets",
                      has(e, d)
                        ? f.targets.filter(
                            (t) => !(t.engine === e && t.device === d),
                          )
                        : [...f.targets, { engine: e, device: d }],
                    )
                  }
                />
              )),
            )}
          </div>
        </fieldset>
        <Checkbox
          label="Enabled (unchecked = paused)"
          checked={f.enabled}
          onChange={(e) => set("enabled", e.target.checked)}
        />
        <ErrorText>{action.error}</ErrorText>
        <div className="flex justify-end gap-2">
          <Button type="button" variant="outline" onClick={onClose}>
            Cancel
          </Button>
          <Button
            type="submit"
            disabled={action.busy || f.targets.length === 0}
          >
            Save
          </Button>
        </div>
      </form>
    </Modal>
  );
}
