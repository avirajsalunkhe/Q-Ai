import { useEffect, useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Button } from "@/components/ui/button";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Notice,
  Select,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import {
  ENGINE_LABEL,
  ENGINES,
  type Engine,
  type ExecutionLimits,
} from "@/lib/executions";
import { formatDateTime } from "@/lib/format";
import { api } from "@/lib/session";
import { useAction, useLoad } from "@/lib/useLoad";

const PATH = "/api/v1/admin/execution-limits";

type NumericKey = {
  [K in keyof ExecutionLimits]-?: ExecutionLimits[K] extends number ? K : never;
}[keyof ExecutionLimits];

const NUMBERS: { key: NumericKey; label: string; hint?: string }[] =
  [
    { key: "maxWorkers", label: "Workers per shard" },
    { key: "maxShards", label: "Shards per run" },
    { key: "maxRetries", label: "Retries" },
    { key: "maxTestTimeoutMs", label: "Test timeout (ms)" },
    {
      key: "maxRunMinutes",
      label: "Run timeout (minutes)",
      hint: "A project's policy can lower it",
    },
    {
      key: "maxConcurrentRuns",
      label: "Concurrent runs (platform)",
    },
    { key: "containerCpus", label: "Container CPUs" },
    { key: "containerMemoryMb", label: "Container memory (MB)" },
    {
      key: "artifactRetentionDays",
      label: "Artifact retention (days)",
      hint: "Upper bound; a project's retention can be shorter",
    },
  ];

/** Administration: the platform's test execution resource limits (enforced by the backend on every run). */
export function ExecutionLimitsPage() {
  const notify = useToast();
  const action = useAction();
  const limits = useLoad(() => api.get<ExecutionLimits>(PATH), []);
  const [f, setF] = useState<ExecutionLimits | null>(null);
  useEffect(() => setF(limits.data), [limits.data]);
  if (limits.error) return <ErrorText>{limits.error}</ErrorText>;
  if (!f) return <p className="text-sm text-muted">Loading…</p>;
  const set = <K extends keyof ExecutionLimits>(k: K, v: ExecutionLimits[K]) =>
    setF({ ...f, [k]: v });
  const toggle = (e: Engine) =>
    set(
      "allowedEngines",
      f.allowedEngines.includes(e)
        ? f.allowedEngines.filter((x) => x !== e)
        : [...f.allowedEngines, e],
    );
  const save = () =>
    action.run(async () => {
      const saved = await api.put<ExecutionLimits>(PATH, f);
      setF(saved);
      notify("success", "Execution limits saved");
    });
  return (
    <>
      <PageTitle
        title="Execution limits"
        description="Upper bounds for every test run on this platform. Requests beyond them are refused, not trimmed."
      />
      <form
        className="max-w-3xl space-y-5"
        onSubmit={(e) => {
          e.preventDefault();
          void save();
        }}
      >
        <div className="grid gap-3 sm:grid-cols-3">
          {NUMBERS.map((n) => (
            <Field key={n.key} label={n.label} hint={n.hint}>
              <Input
                type="number"
                min={n.key === "maxRetries" ? 0 : 1}
                step={n.key === "containerCpus" ? 0.5 : 1}
                value={String(f[n.key] ?? "")}
                onChange={(e) => set(n.key, Number(e.target.value))}
                required
              />
            </Field>
          ))}
        </div>
        <Field
          label="Isolation"
          hint="Container: non-root, read-only, CPU/memory limits, internal network behind the egress proxy (needs Docker on the worker). Process: the Node permission model and the egress proxy on the worker host."
        >
          <Select
            value={f.isolation}
            onChange={(e) =>
              set("isolation", e.target.value as ExecutionLimits["isolation"])
            }
          >
            <option value="CONTAINER">Container (recommended)</option>
            <option value="PROCESS">Process</option>
          </Select>
        </Field>
        <fieldset>
          <legend className="mb-1 text-sm font-medium">Allowed browsers</legend>
          <div className="flex flex-wrap gap-4">
            {ENGINES.map((e) => (
              <Checkbox
                key={e}
                label={ENGINE_LABEL[e]}
                checked={f.allowedEngines.includes(e)}
                onChange={() => toggle(e)}
              />
            ))}
          </div>
        </fieldset>
        <div className="flex flex-wrap gap-6">
          <Checkbox
            label="Allow headed (visible) browsers"
            checked={f.allowHeaded}
            onChange={(e) => set("allowHeaded", e.target.checked)}
          />
          <Checkbox
            label="Allow video recording"
            checked={f.allowVideo}
            onChange={(e) => set("allowVideo", e.target.checked)}
          />
        </div>
        {f.allowedEngines.length === 0 && (
          <Notice>Allow at least one browser.</Notice>
        )}
        <ErrorText>{action.error}</ErrorText>
        <div className="flex items-center gap-3">
          <Button
            type="submit"
            disabled={action.busy || f.allowedEngines.length === 0}
          >
            Save limits
          </Button>
          {f.updatedAt && (
            <span className="text-xs text-muted">
              Last changed {formatDateTime(f.updatedAt)}
            </span>
          )}
        </div>
      </form>
    </>
  );
}
