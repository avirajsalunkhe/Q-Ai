import { useState, type FormEvent } from "react";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Notice,
  Select,
  Table,
  Td,
} from "@/components/ui/form";
import { humanize } from "@/lib/format";
import { api } from "@/lib/session";
import type { AiAgentOverride, AiPolicy, AiTier } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

/** The 14 pipeline agents in order (the orchestrator cannot be disabled), then the script-authoring agent of script runs. */
export const AGENT_TYPES = [
  "orchestrator",
  "discovery",
  "ui-rendering",
  "ui-functionality",
  "api-analysis",
  "integration",
  "security-analysis",
  "test-design",
  "script-generation",
  "validation",
  "change-detection",
  "failure-analysis",
  "optimization",
  "maintenance",
  "script-authoring",
] as const;

/** Builds the PUT body from the form state; empty budget inputs mean "no job budget". */
export function policyBody(
  allowed: string[],
  fallback: boolean,
  tokenBudget: string,
  costBudgetUsd: string,
  parallel: string,
  overrides: Record<string, AiAgentOverride>,
) {
  return {
    allowedProviders: allowed,
    fallbackEnabled: fallback,
    jobTokenBudget: tokenBudget.trim() === "" ? null : Number(tokenBudget),
    jobCostBudgetMicros:
      costBudgetUsd.trim() === ""
        ? null
        : Math.round(Number(costBudgetUsd) * 1_000_000),
    maxParallelAgents: Number(parallel),
    agentOverrides: Object.fromEntries(
      Object.entries(overrides).filter(
        ([, o]) => o.enabled === false || o.tier || o.maxOutputTokens,
      ),
    ),
  };
}

export function AiPolicyTab({ project, can }: TabProps) {
  const editable = can("ai.configure") && project.status === "ACTIVE";
  const policy = useLoad(
    () => api.get<AiPolicy>(`/api/v1/projects/${project.id}/ai/policy`),
    [project.id],
  );
  if (policy.error) return <ErrorText>{policy.error}</ErrorText>;
  if (!policy.data) return <p className="text-muted text-sm">Loading…</p>;
  return (
    <PolicyForm
      key={policy.data.projectId}
      projectId={project.id}
      policy={policy.data}
      editable={editable}
      onSaved={policy.reload}
    />
  );
}

function PolicyForm({
  projectId,
  policy,
  editable,
  onSaved,
}: {
  projectId: string;
  policy: AiPolicy;
  editable: boolean;
  onSaved: () => void;
}) {
  const [allowed, setAllowed] = useState(policy.allowedProviders.join(", "));
  const [fallback, setFallback] = useState(policy.fallbackEnabled);
  const [tokenBudget, setTokenBudget] = useState(
    policy.jobTokenBudget?.toString() ?? "",
  );
  const [costBudget, setCostBudget] = useState(
    policy.jobCostBudgetMicros != null
      ? String(policy.jobCostBudgetMicros / 1_000_000)
      : "",
  );
  const [parallel, setParallel] = useState(String(policy.maxParallelAgents));
  const [overrides, setOverrides] = useState<Record<string, AiAgentOverride>>(
    policy.agentOverrides,
  );
  const [saved, setSaved] = useState(false);
  const save = useAction();

  function override(agent: string, change: AiAgentOverride) {
    setOverrides((o) => ({ ...o, [agent]: { ...o[agent], ...change } }));
  }

  async function submit(event: FormEvent) {
    event.preventDefault();
    setSaved(false);
    const list = allowed
      .split(/[\n,]/)
      .map((s) => s.trim())
      .filter(Boolean);
    const ok = await save.run(() =>
      api.put(
        `/api/v1/projects/${projectId}/ai/policy`,
        policyBody(
          list,
          fallback,
          tokenBudget,
          costBudget,
          parallel,
          overrides,
        ),
      ),
    );
    if (ok) {
      setSaved(true);
      onSaved();
    }
  }

  return (
    <form className="space-y-4" onSubmit={(e) => void submit(e)}>
      {!policy.configured && (
        <Notice>
          No AI policy saved yet: defaults apply (all usable providers, no
          fallback, no job budget).
        </Notice>
      )}
      <ErrorText>{save.error}</ErrorText>
      <Card>
        <CardHeader>
          <CardTitle>Providers and budgets</CardTitle>
        </CardHeader>
        <CardContent className="grid gap-3 md:grid-cols-2">
          <Field
            label="Allowed providers"
            hint="Provider keys in preference order; empty = every usable provider"
          >
            <Input
              disabled={!editable}
              value={allowed}
              onChange={(e) => setAllowed(e.target.value)}
            />
          </Field>
          <Field label="Parallel agents per job" hint="1–16">
            <Input
              disabled={!editable}
              type="number"
              min={1}
              max={16}
              value={parallel}
              onChange={(e) => setParallel(e.target.value)}
            />
          </Field>
          <Field
            label="Token budget per job"
            hint="Empty = no job limit (monthly project limits still apply)"
          >
            <Input
              disabled={!editable}
              type="number"
              min={0}
              value={tokenBudget}
              onChange={(e) => setTokenBudget(e.target.value)}
            />
          </Field>
          <Field label="Cost budget per job (USD)" hint="Empty = no job limit">
            <Input
              disabled={!editable}
              type="number"
              min={0}
              step="any"
              value={costBudget}
              onChange={(e) => setCostBudget(e.target.value)}
            />
          </Field>
          <Checkbox
            label="Fall back to the next allowed provider when one is unavailable"
            disabled={!editable}
            checked={fallback}
            onChange={(e) => setFallback(e.target.checked)}
          />
          <p className="text-muted text-xs">
            Monthly limits:{" "}
            {policy.monthlyTokenLimit?.toLocaleString() ?? "none"} tokens ·{" "}
            {policy.monthlyCostLimitUsd != null
              ? `$${policy.monthlyCostLimitUsd}`
              : "no cost limit"}{" "}
            (edit under Settings).
          </p>
        </CardContent>
      </Card>
      <Card>
        <CardHeader>
          <CardTitle>Agents</CardTitle>
        </CardHeader>
        <CardContent>
          <Table head={["Agent", "Enabled", "Model tier", "Max output tokens"]}>
            {AGENT_TYPES.map((agent) => {
              const o = overrides[agent] ?? {};
              return (
                <tr key={agent}>
                  <Td>{humanize(agent)}</Td>
                  <Td>
                    <Checkbox
                      label={o.enabled === false ? "No" : "Yes"}
                      disabled={!editable || agent === "orchestrator"}
                      checked={o.enabled !== false}
                      onChange={(e) =>
                        override(agent, {
                          enabled: e.target.checked ? null : false,
                        })
                      }
                    />
                  </Td>
                  <Td>
                    <Select
                      disabled={!editable}
                      value={o.tier ?? ""}
                      onChange={(e) =>
                        override(agent, {
                          tier: (e.target.value || null) as AiTier | null,
                        })
                      }
                    >
                      <option value="">Default</option>
                      <option value="FAST">Fast</option>
                      <option value="BALANCED">Balanced</option>
                      <option value="DEEP">Deep</option>
                    </Select>
                  </Td>
                  <Td>
                    <Input
                      disabled={!editable}
                      type="number"
                      min={256}
                      placeholder="Default"
                      value={o.maxOutputTokens?.toString() ?? ""}
                      onChange={(e) =>
                        override(agent, {
                          maxOutputTokens: e.target.value
                            ? Number(e.target.value)
                            : null,
                        })
                      }
                    />
                  </Td>
                </tr>
              );
            })}
          </Table>
        </CardContent>
      </Card>
      {editable && (
        <div className="flex items-center gap-3">
          <Button type="submit" disabled={save.busy}>
            Save AI policy
          </Button>
          {saved && <span className="text-sm text-success">Saved</span>}
        </div>
      )}
    </form>
  );
}
