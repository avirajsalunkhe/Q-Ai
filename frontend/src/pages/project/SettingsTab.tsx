import { useState, type FormEvent } from "react";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Notice,
  Textarea,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type { ExecutionPolicy, GenerationPolicy, Project } from "@/lib/types";
import { useAction } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

/** Splits a textarea of one-per-line / comma-separated values into a trimmed, de-duplicated list. */
export function parseList(text: string): string[] {
  return [
    ...new Set(
      text
        .split(/[\n,]/)
        .map((s) => s.trim())
        .filter(Boolean),
    ),
  ];
}

/** Empty number input = not set (the server applies the default). */
function optionalNumber(text: string): number | undefined {
  return text.trim() === "" ? undefined : Number(text);
}

/** Empty input = unlimited (-1 tells the server to clear the limit). */
function limit(text: string): number {
  return text.trim() === "" ? -1 : Number(text);
}

export function SettingsTab({ project, can, onProjectChanged }: TabProps) {
  const editable = can("project.update") && project.status === "ACTIVE";
  const [name, setName] = useState(project.name);
  const [description, setDescription] = useState(project.description ?? "");
  const [applicationName, setApplicationName] = useState(
    project.applicationName ?? "",
  );
  const [applicationDescription, setApplicationDescription] = useState(
    project.applicationDescription ?? "",
  );
  const [domains, setDomains] = useState(
    (project.allowedDomains ?? []).join("\n"),
  );
  const [execution, setExecution] = useState<ExecutionPolicy>(
    project.executionPolicy ?? {},
  );
  const [generation, setGeneration] = useState<GenerationPolicy>(
    project.generationPolicy ?? {},
  );
  const [retention, setRetention] = useState(
    String(project.artifactRetentionDays ?? 30),
  );
  const [tokenLimit, setTokenLimit] = useState(
    project.aiMonthlyTokenLimit?.toString() ?? "",
  );
  const [costLimit, setCostLimit] = useState(
    project.aiMonthlyCostLimitUsd?.toString() ?? "",
  );
  const [saved, setSaved] = useState(false);
  const save = useAction();
  const lifecycle = useAction();

  async function submit(event: FormEvent) {
    event.preventDefault();
    setSaved(false);
    const ok = await save.run(() =>
      api.patch<Project>(`/api/v1/projects/${project.id}`, {
        name,
        description,
        applicationName,
        applicationDescription,
        allowedDomains: parseList(domains),
        executionPolicy: execution,
        generationPolicy: generation,
        artifactRetentionDays: Number(retention),
        aiMonthlyTokenLimit: limit(tokenLimit),
        aiMonthlyCostLimitUsd: limit(costLimit),
      }),
    );
    if (ok) {
      setSaved(true);
      onProjectChanged();
    }
  }

  return (
    <form className="space-y-4" onSubmit={(e) => void submit(e)}>
      <fieldset disabled={!editable} className="grid gap-4 md:grid-cols-2">
        <Card>
          <CardHeader>
            <CardTitle>Project and application</CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            <Field label="Project name">
              <Input
                required
                maxLength={200}
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </Field>
            <Field label="Description">
              <Textarea
                maxLength={4000}
                value={description}
                onChange={(e) => setDescription(e.target.value)}
              />
            </Field>
            <Field label="Application under test">
              <Input
                maxLength={200}
                value={applicationName}
                onChange={(e) => setApplicationName(e.target.value)}
              />
            </Field>
            <Field label="Application description">
              <Textarea
                maxLength={10000}
                value={applicationDescription}
                onChange={(e) => setApplicationDescription(e.target.value)}
              />
            </Field>
            <Field
              label="Allowed domains"
              hint="One per line: shop.example.com or *.qa.example.com (wildcards do not match the bare domain). Environments may only target these."
            >
              <Textarea
                value={domains}
                onChange={(e) => setDomains(e.target.value)}
              />
            </Field>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle>Policies and limits</CardTitle>
          </CardHeader>
          <CardContent className="space-y-3">
            <p className="text-xs font-semibold uppercase">Execution</p>
            <Field label="Max parallel runs">
              <Input
                type="number"
                min={1}
                max={50}
                value={execution.maxParallelRuns ?? ""}
                onChange={(e) =>
                  setExecution({
                    ...execution,
                    maxParallelRuns: optionalNumber(e.target.value),
                  })
                }
              />
            </Field>
            <Field label="Max run minutes">
              <Input
                type="number"
                min={1}
                max={1440}
                value={execution.maxRunMinutes ?? ""}
                onChange={(e) =>
                  setExecution({
                    ...execution,
                    maxRunMinutes: optionalNumber(e.target.value),
                  })
                }
              />
            </Field>
            <Checkbox
              label="Allow mutation testing (production environments still need separate approval)"
              checked={execution.allowMutationTesting ?? false}
              onChange={(e) =>
                setExecution({
                  ...execution,
                  allowMutationTesting: e.target.checked,
                })
              }
            />
            <Checkbox
              label="Allow scheduled runs"
              checked={execution.allowScheduledRuns ?? false}
              onChange={(e) =>
                setExecution({
                  ...execution,
                  allowScheduledRuns: e.target.checked,
                })
              }
            />
            <p className="pt-2 text-xs font-semibold uppercase">Generation</p>
            <Checkbox
              label="Require human review of generated tests"
              checked={generation.requireHumanReview ?? true}
              onChange={(e) =>
                setGeneration({
                  ...generation,
                  requireHumanReview: e.target.checked,
                })
              }
            />
            <Checkbox
              label="Allow self-healing"
              checked={generation.allowSelfHealing ?? false}
              onChange={(e) =>
                setGeneration({
                  ...generation,
                  allowSelfHealing: e.target.checked,
                })
              }
            />
            <Field label="Max tests per request">
              <Input
                type="number"
                min={1}
                max={500}
                value={generation.maxTestsPerRequest ?? ""}
                onChange={(e) =>
                  setGeneration({
                    ...generation,
                    maxTestsPerRequest: optionalNumber(e.target.value),
                  })
                }
              />
            </Field>
            <p className="pt-2 text-xs font-semibold uppercase">
              Retention and AI usage
            </p>
            <Field label="Artifact retention (days)">
              <Input
                type="number"
                min={1}
                max={3650}
                required
                value={retention}
                onChange={(e) => setRetention(e.target.value)}
              />
            </Field>
            <Field label="AI monthly token limit" hint="Empty = unlimited">
              <Input
                type="number"
                min={0}
                value={tokenLimit}
                onChange={(e) => setTokenLimit(e.target.value)}
              />
            </Field>
            <Field label="AI monthly cost limit (USD)" hint="Empty = unlimited">
              <Input
                type="number"
                min={0}
                step="0.01"
                value={costLimit}
                onChange={(e) => setCostLimit(e.target.value)}
              />
            </Field>
          </CardContent>
        </Card>
      </fieldset>
      <ErrorText>{save.error ?? lifecycle.error}</ErrorText>
      {saved && <Notice>Settings saved.</Notice>}
      <div className="flex gap-2">
        {editable && (
          <Button type="submit" disabled={save.busy}>
            Save settings
          </Button>
        )}
        {can("project.archive") && (
          <Button
            type="button"
            variant="outline"
            disabled={lifecycle.busy}
            onClick={() =>
              void lifecycle
                .run(() =>
                  api.post(
                    `/api/v1/projects/${project.id}/${project.status === "ACTIVE" ? "archive" : "restore"}`,
                  ),
                )
                .then((ok) => ok && onProjectChanged())
            }
          >
            {project.status === "ACTIVE"
              ? "Archive project"
              : "Restore project"}
          </Button>
        )}
      </div>
    </form>
  );
}
