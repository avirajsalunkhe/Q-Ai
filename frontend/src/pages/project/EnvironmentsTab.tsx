import { useState, type FormEvent } from "react";
import { useAuth } from "@/auth/AuthContext";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Select,
  Table,
  Td,
  Textarea,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type { Environment, EnvironmentKind } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";
import { parseList } from "./SettingsTab";

const KIND_LABELS: Record<EnvironmentKind, string> = {
  DEV: "Development",
  QA: "QA",
  STAGING: "Staging",
  PROD: "Production",
  OTHER: "Custom",
};

/** "KEY=value" lines → object. Lines without '=' are ignored. */
export function parseVariables(text: string): Record<string, string> {
  const result: Record<string, string> = {};
  for (const line of text.split("\n")) {
    const index = line.indexOf("=");
    if (index > 0)
      result[line.slice(0, index).trim()] = line.slice(index + 1).trim();
  }
  return result;
}

function formatVariables(
  variables: Record<string, string> | undefined,
): string {
  return Object.entries(variables ?? {})
    .map(([k, v]) => `${k}=${v}`)
    .join("\n");
}

function EnvironmentForm({
  projectId,
  existing,
  onDone,
}: {
  projectId: string;
  existing: Environment | null;
  onDone: () => void;
}) {
  const { hasGlobal } = useAuth();
  const [key, setKey] = useState(existing?.key ?? "");
  const [name, setName] = useState(existing?.name ?? "");
  const [kind, setKind] = useState<EnvironmentKind>(existing?.kind ?? "QA");
  const [baseUrl, setBaseUrl] = useState(existing?.baseUrl ?? "");
  const [apiBaseUrl, setApiBaseUrl] = useState(existing?.apiBaseUrl ?? "");
  const [origins, setOrigins] = useState(
    (existing?.allowedOrigins ?? []).join("\n"),
  );
  const [variables, setVariables] = useState(
    formatVariables(existing?.variables),
  );
  const [readOnly, setReadOnly] = useState(
    existing?.executionRestrictions?.readOnly ?? false,
  );
  const [requireApproval, setRequireApproval] = useState(
    existing?.executionRestrictions?.requireApproval ?? false,
  );
  const [blockedPaths, setBlockedPaths] = useState(
    (existing?.executionRestrictions?.blockedPaths ?? []).join("\n"),
  );
  const [allowMutation, setAllowMutation] = useState(
    existing?.allowMutation ?? kind !== "PROD",
  );
  const [isDefault, setIsDefault] = useState(existing?.isDefault ?? false);
  const action = useAction();
  const prod = kind === "PROD";
  const mayApproveProdMutation = hasGlobal("environment.production_mutation");

  async function submit(event: FormEvent) {
    event.preventDefault();
    const body = {
      key,
      name,
      kind: kind === "OTHER" ? "CUSTOM" : kind,
      baseUrl,
      apiBaseUrl: apiBaseUrl || null,
      allowedOrigins: parseList(origins),
      variables: parseVariables(variables),
      executionRestrictions: {
        readOnly,
        requireApproval,
        blockedPaths: parseList(blockedPaths),
      },
      allowMutation: prod && !mayApproveProdMutation ? false : allowMutation,
      isDefault,
    };
    const ok = await action.run(() =>
      existing
        ? api.patch(
            `/api/v1/projects/${projectId}/environments/${existing.id}`,
            body,
          )
        : api.post(`/api/v1/projects/${projectId}/environments`, body),
    );
    if (ok) onDone();
  }

  return (
    <Card>
      <CardHeader>
        <CardTitle>
          {existing ? `Edit ${existing.name}` : "New environment"}
        </CardTitle>
      </CardHeader>
      <CardContent>
        <form
          className="grid gap-3 md:grid-cols-2"
          onSubmit={(e) => void submit(e)}
        >
          <Field label="Key">
            <Input
              required
              pattern="[a-z0-9][a-z0-9-]{1,62}"
              value={key}
              disabled={existing !== null}
              onChange={(e) => setKey(e.target.value)}
            />
          </Field>
          <Field label="Name">
            <Input
              required
              maxLength={200}
              value={name}
              onChange={(e) => setName(e.target.value)}
            />
          </Field>
          <Field label="Kind">
            <Select
              value={kind}
              onChange={(e) => {
                const next = e.target.value as EnvironmentKind;
                setKind(next);
                if (next === "PROD") setAllowMutation(false);
              }}
            >
              {Object.entries(KIND_LABELS).map(([value, label]) => (
                <option key={value} value={value}>
                  {label}
                </option>
              ))}
            </Select>
          </Field>
          <Field
            label="Base URL"
            hint="Must be within the project's allowed domains and an approved network."
          >
            <Input
              type="url"
              required
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
            />
          </Field>
          <Field label="API base URL">
            <Input
              type="url"
              value={apiBaseUrl}
              onChange={(e) => setApiBaseUrl(e.target.value)}
            />
          </Field>
          <Field
            label="Additional allowed origins"
            hint="One per line, e.g. https://sso.example.com"
          >
            <Textarea
              value={origins}
              onChange={(e) => setOrigins(e.target.value)}
            />
          </Field>
          <Field
            label="Variables"
            hint="KEY=value per line. Not for secrets: use credentials."
          >
            <Textarea
              value={variables}
              onChange={(e) => setVariables(e.target.value)}
            />
          </Field>
          <Field
            label="Blocked paths"
            hint="One per line; runs never open these."
          >
            <Textarea
              value={blockedPaths}
              onChange={(e) => setBlockedPaths(e.target.value)}
            />
          </Field>
          <div className="space-y-2 md:col-span-2">
            <Checkbox
              label="Read-only (no state-changing actions)"
              checked={readOnly}
              onChange={(e) => setReadOnly(e.target.checked)}
            />
            <Checkbox
              label="Require approval before each run"
              checked={requireApproval}
              onChange={(e) => setRequireApproval(e.target.checked)}
            />
            <Checkbox
              label={
                prod
                  ? "Allow automated mutation testing in PRODUCTION"
                  : "Allow automated mutation testing"
              }
              checked={allowMutation}
              disabled={prod && !mayApproveProdMutation}
              onChange={(e) => setAllowMutation(e.target.checked)}
            />
            {prod && (
              <p className="text-warning text-xs">
                Production is blocked for mutation testing by default.
                {mayApproveProdMutation
                  ? " Enabling it is audited."
                  : " Only users with the environment.production_mutation permission can enable it."}
              </p>
            )}
            <Checkbox
              label="Default environment"
              checked={isDefault}
              onChange={(e) => setIsDefault(e.target.checked)}
            />
          </div>
          <div className="space-y-2 md:col-span-2">
            <ErrorText>{action.error}</ErrorText>
            <div className="flex gap-2">
              <Button type="submit" disabled={action.busy}>
                Save environment
              </Button>
              <Button type="button" variant="outline" onClick={onDone}>
                Cancel
              </Button>
            </div>
          </div>
        </form>
      </CardContent>
    </Card>
  );
}

export function EnvironmentsTab({ project, can }: TabProps) {
  const manage = can("environment.manage") && project.status === "ACTIVE";
  const environments = useLoad(
    () => api.get<Environment[]>(`/api/v1/projects/${project.id}/environments`),
    [project.id],
  );
  const [editing, setEditing] = useState<Environment | "new" | null>(null);

  function done() {
    setEditing(null);
    environments.reload();
  }

  return (
    <div className="space-y-4">
      <ErrorText>{environments.error}</ErrorText>
      <Table head={["Environment", "Kind", "Base URL", "Mutation", ""]}>
        {(environments.data ?? []).map((env) => (
          <tr key={env.id}>
            <Td>
              {env.name} {env.isDefault && <Badge>default</Badge>}
            </Td>
            <Td>{KIND_LABELS[env.kind]}</Td>
            <Td className="max-w-72 truncate">{env.baseUrl}</Td>
            <Td>
              <Badge
                tone={
                  env.allowMutation
                    ? env.kind === "PROD"
                      ? "danger"
                      : "warning"
                    : "neutral"
                }
              >
                {env.allowMutation ? "allowed" : "blocked"}
              </Badge>
            </Td>
            <Td>
              {manage && (
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => setEditing(env)}
                >
                  Edit
                </Button>
              )}
            </Td>
          </tr>
        ))}
      </Table>
      {manage && editing === null && (
        <Button onClick={() => setEditing("new")}>Add environment</Button>
      )}
      {editing !== null && (
        <EnvironmentForm
          key={editing === "new" ? "new" : editing.id}
          projectId={project.id}
          existing={editing === "new" ? null : editing}
          onDone={done}
        />
      )}
    </div>
  );
}
