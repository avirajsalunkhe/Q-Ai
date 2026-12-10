import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { useConfirm } from "@/components/ui/dialog";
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
import { api } from "@/lib/session";
import type { AiAdapter, AiModel, AiProvider, AiTier } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";

const ADAPTERS: AiAdapter[] = ["ANTHROPIC", "OPENAI", "GEMINI"];
const TIERS: AiTier[] = ["FAST", "BALANCED", "DEEP"];

/** A provider is offered to the AI engine only when all three hold (projects may restrict further). */
export function providerUsable(p: AiProvider): boolean {
  return p.enabled && p.dataSharingApproved && p.models.some((m) => m.enabled);
}

/**
 * Administration › AI providers: the provider catalogue every project shares. Model identifiers, prices and limits
 * are configuration (nothing is hard-coded in the engine). API keys are not entered here: each project stores its
 * provider key as an API_KEY credential, so keys stay in the encrypted vault.
 */
export function AiProvidersPage() {
  const providers = useLoad(
    () => api.get<AiProvider[]>("/api/v1/admin/ai/providers"),
    [],
  );
  const action = useAction();
  const confirm = useConfirm();

  async function toggle(
    p: AiProvider,
    change: Partial<Pick<AiProvider, "enabled" | "dataSharingApproved">>,
  ) {
    if (change.dataSharingApproved) {
      const ok = await confirm({
        title: `Approve data sharing with ${p.displayName}?`,
        message:
          "Application content (pages, API metadata, test cases) of projects that allow this provider will be sent to it. The approval is audited with your name.",
        confirmLabel: "Approve",
      });
      if (!ok) return;
    }
    const done = await action.run(() =>
      api.put(`/api/v1/admin/ai/providers/${p.providerKey}`, {
        displayName: p.displayName,
        adapter: p.adapter,
        enabled: change.enabled ?? p.enabled,
        dataSharingApproved:
          change.dataSharingApproved ?? p.dataSharingApproved,
        maxConcurrency: p.maxConcurrency,
        requestsPerMinute: p.requestsPerMinute,
        requestTimeoutMs: p.requestTimeoutMs,
      }),
    );
    if (done) providers.reload();
  }

  return (
    <>
      <PageTitle title="AI providers" />
      <p className="text-muted mb-4 text-sm">
        Agents use a provider only when it is enabled, approved for data sharing
        and has an enabled model, the project allows it, and the project has an
        active API key credential for it. Fallback to another provider happens
        only between providers that pass all of these checks and only in
        projects that enable fallback.
      </p>
      <ErrorText>{providers.error ?? action.error}</ErrorText>
      <div className="space-y-4">
        {(providers.data ?? []).map((p) => (
          <Card key={p.providerKey}>
            <CardHeader>
              <CardTitle>
                {p.displayName}{" "}
                <span className="text-muted font-mono text-xs">
                  ({p.providerKey})
                </span>{" "}
                <Badge tone={providerUsable(p) ? "success" : "neutral"}>
                  {providerUsable(p) ? "Usable" : "Not usable"}
                </Badge>
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-3">
              <div className="flex flex-wrap items-center gap-4 text-sm">
                <span>Adapter: {p.adapter}</span>
                <span>
                  Limits: {p.maxConcurrency} concurrent · {p.requestsPerMinute}
                  /min · {p.requestTimeoutMs / 1000}s timeout
                </span>
                <span>
                  Data sharing:{" "}
                  {p.dataSharingApproved
                    ? `approved${p.approvedAt ? ` ${new Date(p.approvedAt).toLocaleDateString()}` : ""}`
                    : "not approved"}
                </span>
              </div>
              <div className="flex flex-wrap gap-2">
                <Button
                  size="sm"
                  variant="outline"
                  disabled={action.busy}
                  onClick={() => void toggle(p, { enabled: !p.enabled })}
                >
                  {p.enabled ? "Disable" : "Enable"}
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  disabled={action.busy}
                  onClick={() =>
                    void toggle(p, {
                      dataSharingApproved: !p.dataSharingApproved,
                    })
                  }
                >
                  {p.dataSharingApproved
                    ? "Revoke data-sharing approval"
                    : "Approve data sharing"}
                </Button>
              </div>
              <ModelTable provider={p} onChanged={providers.reload} />
            </CardContent>
          </Card>
        ))}
      </div>
      <AddProvider onAdded={providers.reload} />
    </>
  );
}

function ModelTable({
  provider,
  onChanged,
}: {
  provider: AiProvider;
  onChanged: () => void;
}) {
  const action = useAction();
  const [modelId, setModelId] = useState("");
  const [tier, setTier] = useState<AiTier>("BALANCED");
  const [inputPrice, setInputPrice] = useState("");
  const [outputPrice, setOutputPrice] = useState("");
  const [maxOutput, setMaxOutput] = useState("16000");
  const [context, setContext] = useState("200000");

  async function add(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post(`/api/v1/admin/ai/providers/${provider.providerKey}/models`, {
        modelId,
        tier,
        inputUsdPerMtok: Number(inputPrice),
        outputUsdPerMtok: Number(outputPrice),
        maxOutputTokens: Number(maxOutput),
        contextWindowTokens: Number(context),
        enabled: true,
      }),
    );
    if (ok) {
      setModelId("");
      onChanged();
    }
  }

  function setEnabled(m: AiModel, enabled: boolean) {
    void action
      .run(() =>
        api.put(`/api/v1/admin/ai/models/${m.id}`, {
          modelId: m.modelId,
          tier: m.tier,
          inputUsdPerMtok: m.inputUsdPerMtok,
          outputUsdPerMtok: m.outputUsdPerMtok,
          cacheReadUsdPerMtok: m.cacheReadUsdPerMtok ?? null,
          cacheWriteUsdPerMtok: m.cacheWriteUsdPerMtok ?? null,
          maxOutputTokens: m.maxOutputTokens,
          contextWindowTokens: m.contextWindowTokens,
          enabled,
        }),
      )
      .then(onChanged);
  }

  return (
    <>
      <ErrorText>{action.error}</ErrorText>
      <Table
        head={[
          "Model",
          "Tier",
          "Input $/MTok",
          "Output $/MTok",
          "Max output",
          "Context",
          "Enabled",
          "",
        ]}
      >
        {provider.models.map((m) => (
          <tr key={m.id}>
            <Td className="font-mono">{m.modelId}</Td>
            <Td>{m.tier}</Td>
            <Td>{m.inputUsdPerMtok}</Td>
            <Td>{m.outputUsdPerMtok}</Td>
            <Td>{m.maxOutputTokens.toLocaleString()}</Td>
            <Td>{m.contextWindowTokens.toLocaleString()}</Td>
            <Td>
              <Checkbox
                label={m.enabled ? "Yes" : "No"}
                checked={m.enabled}
                disabled={action.busy}
                onChange={(e) => setEnabled(m, e.target.checked)}
              />
            </Td>
            <Td>
              <Button
                size="sm"
                variant="ghost"
                disabled={action.busy}
                onClick={() =>
                  void action
                    .run(() => api.del(`/api/v1/admin/ai/models/${m.id}`))
                    .then(onChanged)
                }
              >
                Remove
              </Button>
            </Td>
          </tr>
        ))}
      </Table>
      <form
        className="flex flex-wrap items-end gap-3"
        onSubmit={(e) => void add(e)}
      >
        <Field
          label="Model identifier"
          hint="Exactly as the provider's API expects it"
        >
          <Input
            required
            maxLength={100}
            value={modelId}
            onChange={(e) => setModelId(e.target.value)}
          />
        </Field>
        <Field label="Tier">
          <Select
            value={tier}
            onChange={(e) => setTier(e.target.value as AiTier)}
          >
            {TIERS.map((t) => (
              <option key={t}>{t}</option>
            ))}
          </Select>
        </Field>
        <Field label="Input $ / million tokens">
          <Input
            required
            type="number"
            min={0}
            step="any"
            value={inputPrice}
            onChange={(e) => setInputPrice(e.target.value)}
          />
        </Field>
        <Field label="Output $ / million tokens">
          <Input
            required
            type="number"
            min={0}
            step="any"
            value={outputPrice}
            onChange={(e) => setOutputPrice(e.target.value)}
          />
        </Field>
        <Field label="Max output tokens">
          <Input
            required
            type="number"
            min={1}
            value={maxOutput}
            onChange={(e) => setMaxOutput(e.target.value)}
          />
        </Field>
        <Field label="Context window">
          <Input
            required
            type="number"
            min={1}
            value={context}
            onChange={(e) => setContext(e.target.value)}
          />
        </Field>
        <Button type="submit" size="sm" disabled={action.busy}>
          Add model
        </Button>
      </form>
    </>
  );
}

function AddProvider({ onAdded }: { onAdded: () => void }) {
  const action = useAction();
  const [key, setKey] = useState("");
  const [name, setName] = useState("");
  const [adapter, setAdapter] = useState<AiAdapter>("ANTHROPIC");
  const [concurrency, setConcurrency] = useState("4");
  const [rpm, setRpm] = useState("60");

  async function add(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.put(`/api/v1/admin/ai/providers/${key}`, {
        displayName: name,
        adapter,
        enabled: false,
        dataSharingApproved: false,
        maxConcurrency: Number(concurrency),
        requestsPerMinute: Number(rpm),
      }),
    );
    if (ok) {
      setKey("");
      setName("");
      onAdded();
    }
  }

  return (
    <Card className="mt-4">
      <CardHeader>
        <CardTitle>Add a provider</CardTitle>
      </CardHeader>
      <CardContent>
        <Notice>
          New providers start disabled and unapproved. Add models, then enable
          and approve.
        </Notice>
        <ErrorText>{action.error}</ErrorText>
        <form
          className="mt-3 flex flex-wrap items-end gap-3"
          onSubmit={(e) => void add(e)}
        >
          <Field
            label="Key"
            hint="Lowercase, e.g. anthropic-main; projects reference it"
          >
            <Input
              required
              pattern="[a-z0-9][a-z0-9._\-]{0,63}"
              value={key}
              onChange={(e) => setKey(e.target.value)}
            />
          </Field>
          <Field label="Display name">
            <Input
              required
              maxLength={120}
              value={name}
              onChange={(e) => setName(e.target.value)}
            />
          </Field>
          <Field label="Adapter">
            <Select
              value={adapter}
              onChange={(e) => setAdapter(e.target.value as AiAdapter)}
            >
              {ADAPTERS.map((a) => (
                <option key={a}>{a}</option>
              ))}
            </Select>
          </Field>
          <Field label="Max concurrent requests">
            <Input
              required
              type="number"
              min={1}
              max={64}
              value={concurrency}
              onChange={(e) => setConcurrency(e.target.value)}
            />
          </Field>
          <Field label="Requests per minute">
            <Input
              required
              type="number"
              min={1}
              max={10000}
              value={rpm}
              onChange={(e) => setRpm(e.target.value)}
            />
          </Field>
          <Button type="submit" disabled={action.busy}>
            Add provider
          </Button>
        </form>
      </CardContent>
    </Card>
  );
}
