import { useEffect, useMemo, useState, type FormEvent } from "react";
import { useSearchParams } from "react-router-dom";
import { CircleAlert, CircleCheck, TriangleAlert } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/dialog";
import { EmptyState } from "@/components/ui/empty-state";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Select,
  Textarea,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import { compactNumber, humanize } from "@/lib/format";
import { api, errorMessage } from "@/lib/session";
import {
  BROWSERS,
  TEST_CATEGORIES,
  type Browser,
  type PreflightResult,
  type ProjectJob,
  type StudioOptions,
  type StudioRequest,
  type StudioSubmission,
  type TestCategory,
} from "@/lib/types";
import { useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { SignInPrompts } from "./DiscoveryPanel";
import { JobControls } from "./JobControls";
import { JobList } from "./JobList";
import { LogView } from "./LogView";
import { JobStateBadge, ProjectGate, Section } from "./common";

export function StudioPage() {
  return (
    <ProjectGate permission="exploration.run">
      {(p) => <Studio projectId={p.id} />}
    </ProjectGate>
  );
}

interface FormState {
  environmentId: string;
  url: string;
  moduleName: string;
  prompt: string;
  authProfileId: string;
  categories: TestCategory[];
  explorationDepth: number;
  provider: string;
  model: string;
  maxTokens: number;
  browsers: Browser[];
  width: number;
  height: number;
  headless: boolean;
  maxRunMinutes: number;
  mode: "READ_ONLY" | "MUTATION";
  mutationApproved: boolean;
}

/** Builds the API request from the form (blank optional fields are omitted). */
export function toStudioRequest(f: FormState): StudioRequest {
  return {
    environmentId: f.environmentId,
    url: f.url.trim(),
    ...(f.moduleName.trim() ? { moduleName: f.moduleName.trim() } : {}),
    ...(f.prompt.trim() ? { prompt: f.prompt.trim() } : {}),
    ...(f.authProfileId ? { authProfileId: f.authProfileId } : {}),
    categories: f.categories,
    explorationDepth: f.explorationDepth,
    provider: f.provider,
    model: f.model.trim(),
    maxTokens: f.maxTokens,
    browsers: f.browsers,
    viewport: { width: f.width, height: f.height },
    headless: f.headless,
    maxRunMinutes: f.maxRunMinutes,
    mode: f.mode,
  };
}

const CHECK_ICON = {
  PASS: CircleCheck,
  WARN: TriangleAlert,
  FAIL: CircleAlert,
};
const CHECK_TONE = {
  PASS: "text-success",
  WARN: "text-warning",
  FAIL: "text-danger",
};

function Studio({ projectId }: { projectId: string }) {
  const [search] = useSearchParams();
  const initialModule = search.get("module") ?? "";
  const { can } = useProject();
  const confirm = useConfirm();
  const notify = useToast();
  const options = useLoad(
    () =>
      api.get<StudioOptions>(`/api/v1/projects/${projectId}/studio/options`),
    [projectId],
  );
  const [form, setForm] = useState<FormState | null>(null);
  const [preflight, setPreflight] = useState<PreflightResult | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [idempotencyKey, setIdempotencyKey] = useState(() =>
    crypto.randomUUID(),
  );
  const [selected, setSelected] = useState<ProjectJob | null>(null);
  const [refresh, setRefresh] = useState(0);

  const o = options.data;
  useEffect(() => {
    if (!o) return;
    const env = o.environments.find((e) => e.isDefault) ?? o.environments[0];
    setForm({
      environmentId: env?.id ?? "",
      url: env?.baseUrl ?? "",
      moduleName: initialModule.slice(0, 200),
      prompt: "",
      authProfileId: "",
      categories: ["FUNCTIONAL", "SMOKE"],
      explorationDepth: 2,
      provider: o.providers[0] ?? "",
      model: "",
      maxTokens: 200_000,
      browsers: ["CHROMIUM"],
      width: 1366,
      height: 768,
      headless: true,
      maxRunMinutes: Math.min(30, o.executionPolicy.maxRunMinutes),
      mode: "READ_ONLY",
      mutationApproved: false,
    });
  }, [o, initialModule]);

  const env = useMemo(
    () => o?.environments.find((e) => e.id === form?.environmentId),
    [o, form?.environmentId],
  );
  const profiles = useMemo(
    () =>
      o?.authProfiles.filter(
        (a) => !a.environmentId || a.environmentId === form?.environmentId,
      ) ?? [],
    [o, form?.environmentId],
  );

  if (options.error) return <ErrorText>{options.error}</ErrorText>;
  if (!o || !form)
    return <p className="text-sm text-muted">Loading studio options…</p>;

  const set = <K extends keyof FormState>(k: K, v: FormState[K]) => {
    setForm({ ...form, [k]: v });
    setPreflight(null);
  };
  const toggle = <T,>(list: T[], v: T) =>
    list.includes(v) ? list.filter((x) => x !== v) : [...list, v];
  const mutationBlocked = form.mode === "MUTATION" && !form.mutationApproved;

  async function runPreflight(e?: FormEvent) {
    e?.preventDefault();
    if (!form) return;
    setBusy(true);
    setError(null);
    try {
      setPreflight(
        await api.post<PreflightResult>(
          `/api/v1/projects/${projectId}/studio/preflight`,
          toStudioRequest(form),
        ),
      );
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  }

  async function submit() {
    if (!form || !preflight?.ok) return;
    if (form.mode === "MUTATION") {
      const ok = await confirm({
        title: "Submit a mutation-mode request?",
        message:
          "Agents may create, change or delete data in this environment. Only continue if that is approved.",
        confirmLabel: "Submit with mutation",
        destructive: true,
      });
      if (!ok) return;
    }
    setBusy(true);
    setError(null);
    try {
      const r = await api.post<StudioSubmission>(
        `/api/v1/projects/${projectId}/studio/requests`,
        toStudioRequest(form),
        { "Idempotency-Key": idempotencyKey },
      );
      setPreflight(r.preflight);
      setSelected(r.job);
      setRefresh((n) => n + 1);
      setIdempotencyKey(crypto.randomUUID());
      notify(
        "success",
        r.job.workerAvailable
          ? "Request queued"
          : "Request recorded; it waits until an exploration worker is available",
      );
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <PageTitle
        title="AI Studio"
        description="Describe what to explore and test. Every request is validated against the project's real policies before it is recorded."
      />
      <SignInPrompts projectId={projectId} canRun={can("exploration.run")} />
      {!o.explorationWorkerAvailable && (
        <p
          role="note"
          className="mb-4 rounded-md border border-warning/40 bg-warning/10 p-3 text-sm"
        >
          No exploration worker is connected. Requests are validated and saved
          as queued jobs, and start when an exploration worker comes
          online. Nothing is simulated.
        </p>
      )}
      <div className="grid gap-4 xl:grid-cols-[minmax(0,1fr)_24rem]">
        <form
          onSubmit={(e) => void runPreflight(e)}
          className="space-y-4"
          aria-label="Studio request"
        >
          <Section title="Target">
            <div className="grid gap-3 md:grid-cols-2">
              <Field label="Environment">
                <Select
                  required
                  value={form.environmentId}
                  onChange={(e) => {
                    const next = o.environments.find(
                      (x) => x.id === e.target.value,
                    );
                    setForm({
                      ...form,
                      environmentId: e.target.value,
                      url: next?.baseUrl ?? form.url,
                      authProfileId: "",
                    });
                    setPreflight(null);
                  }}
                >
                  {o.environments.length === 0 && (
                    <option value="">No environments</option>
                  )}
                  {o.environments.map((e) => (
                    <option key={e.id} value={e.id}>
                      {e.name} ({e.kind})
                    </option>
                  ))}
                </Select>
              </Field>
              <Field
                label="Start URL"
                hint={env ? `Must belong to ${env.baseUrl}` : undefined}
              >
                <Input
                  required
                  type="url"
                  value={form.url}
                  onChange={(e) => set("url", e.target.value)}
                />
              </Field>
              <Field
                label="Module name"
                hint="Optional: limit the work to one module"
              >
                <Input
                  value={form.moduleName}
                  maxLength={200}
                  onChange={(e) => set("moduleName", e.target.value)}
                />
              </Field>
              <Field
                label="Auth profile"
                hint="Optional: sign in before exploring"
              >
                <Select
                  value={form.authProfileId}
                  onChange={(e) => set("authProfileId", e.target.value)}
                >
                  <option value="">None (anonymous)</option>
                  {profiles.map((a) => (
                    <option key={a.id} value={a.id}>
                      {a.name} ({humanize(a.kind)})
                      {a.requiresInteraction ? " · needs interaction" : ""}
                    </option>
                  ))}
                </Select>
              </Field>
            </div>
            <div className="mt-3">
              <Field
                label="Instructions"
                hint="Optional. Leave empty for URL-only exploration, or describe the flows and rules to cover."
              >
                <Textarea
                  rows={4}
                  maxLength={8000}
                  value={form.prompt}
                  onChange={(e) => set("prompt", e.target.value)}
                />
              </Field>
            </div>
          </Section>

          <Section title="Test design">
            <fieldset>
              <legend className="mb-2 text-sm font-medium">
                Test categories
              </legend>
              <div className="grid grid-cols-2 gap-1 sm:grid-cols-3 lg:grid-cols-4">
                {TEST_CATEGORIES.map((c) => (
                  <Checkbox
                    key={c}
                    label={humanize(c)}
                    checked={form.categories.includes(c)}
                    onChange={() =>
                      set("categories", toggle(form.categories, c))
                    }
                  />
                ))}
              </div>
            </fieldset>
            <div className="mt-3 grid gap-3 md:grid-cols-2">
              <Field
                label={`Exploration depth: ${form.explorationDepth}`}
                hint="1 = start page only, 5 = deepest"
              >
                <input
                  type="range"
                  min={1}
                  max={5}
                  value={form.explorationDepth}
                  onChange={(e) =>
                    set("explorationDepth", Number(e.target.value))
                  }
                  className="w-full accent-[var(--color-primary)]"
                />
              </Field>
            </div>
          </Section>

          <Section title="AI">
            <div className="grid gap-3 md:grid-cols-3">
              <Field
                label="Provider"
                hint={
                  o.providers.length
                    ? undefined
                    : "No AI provider key in this project"
                }
              >
                <Select
                  value={form.provider}
                  onChange={(e) => set("provider", e.target.value)}
                >
                  {o.providers.length === 0 && (
                    <option value="">None configured</option>
                  )}
                  {o.providers.map((p) => (
                    <option key={p} value={p}>
                      {p}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Model">
                <Input
                  required
                  value={form.model}
                  onChange={(e) => set("model", e.target.value)}
                  placeholder="model id"
                />
              </Field>
              <Field
                label="Max token budget"
                hint={`Used this month: ${compactNumber(o.aiTokensUsedThisMonth)}${o.aiMonthlyTokenLimit ? ` of ${compactNumber(o.aiMonthlyTokenLimit)}` : ""}`}
              >
                <Input
                  type="number"
                  min={1000}
                  max={50_000_000}
                  step={1000}
                  value={form.maxTokens}
                  onChange={(e) => set("maxTokens", Number(e.target.value))}
                />
              </Field>
            </div>
          </Section>

          <Section title="Browser and execution policy">
            <fieldset>
              <legend className="mb-2 text-sm font-medium">Browsers</legend>
              <div className="flex flex-wrap gap-4">
                {BROWSERS.map((b) => (
                  <Checkbox
                    key={b}
                    label={humanize(b)}
                    checked={form.browsers.includes(b)}
                    onChange={() => set("browsers", toggle(form.browsers, b))}
                  />
                ))}
                <Checkbox
                  label="Headless"
                  checked={form.headless}
                  onChange={(e) => set("headless", e.target.checked)}
                />
              </div>
            </fieldset>
            <div className="mt-3 grid gap-3 md:grid-cols-3">
              <Field label="Viewport width">
                <Input
                  type="number"
                  min={320}
                  max={3840}
                  value={form.width}
                  onChange={(e) => set("width", Number(e.target.value))}
                />
              </Field>
              <Field label="Viewport height">
                <Input
                  type="number"
                  min={320}
                  max={2160}
                  value={form.height}
                  onChange={(e) => set("height", Number(e.target.value))}
                />
              </Field>
              <Field
                label="Max run minutes"
                hint={`Project limit: ${o.executionPolicy.maxRunMinutes}`}
              >
                <Input
                  type="number"
                  min={1}
                  max={o.executionPolicy.maxRunMinutes}
                  value={form.maxRunMinutes}
                  onChange={(e) => set("maxRunMinutes", Number(e.target.value))}
                />
              </Field>
            </div>
            <fieldset className="mt-3 space-y-2">
              <legend className="mb-1 text-sm font-medium">Mode</legend>
              <label className="flex items-center gap-2 text-sm">
                <input
                  type="radio"
                  name="mode"
                  checked={form.mode === "READ_ONLY"}
                  onChange={() => set("mode", "READ_ONLY")}
                />
                Read-only (no form submissions that change data)
              </label>
              <label className="flex items-center gap-2 text-sm">
                <input
                  type="radio"
                  name="mode"
                  checked={form.mode === "MUTATION"}
                  disabled={
                    !env?.mutationAllowed ||
                    !o.executionPolicy.allowMutationTesting
                  }
                  onChange={() => set("mode", "MUTATION")}
                />
                Mutation testing
                {(!env?.mutationAllowed ||
                  !o.executionPolicy.allowMutationTesting) && (
                  <span className="text-xs text-muted">
                    (not allowed by the environment or project policy)
                  </span>
                )}
              </label>
              {form.mode === "MUTATION" && (
                <Checkbox
                  label="I have explicit approval to change data in this environment"
                  checked={form.mutationApproved}
                  onChange={(e) =>
                    setForm({ ...form, mutationApproved: e.target.checked })
                  }
                />
              )}
            </fieldset>
          </Section>

          {error && <ErrorText>{error}</ErrorText>}
          <div className="flex flex-wrap gap-2">
            <Button type="submit" variant="outline" disabled={busy}>
              Run preflight
            </Button>
            <Button
              type="button"
              disabled={busy || !preflight?.ok || mutationBlocked}
              onClick={() => void submit()}
              title={
                !preflight?.ok ? "Run a passing preflight first" : undefined
              }
            >
              Submit request
            </Button>
          </div>
        </form>

        <div className="space-y-4">
          <Section title="Preflight">
            {!preflight ? (
              <p className="text-sm text-muted">
                Run the preflight to check the request against the platform.
              </p>
            ) : (
              <div className="space-y-2">
                <Badge tone={preflight.ok ? "success" : "danger"}>
                  {preflight.ok ? "Ready to submit" : "Blocked"}
                </Badge>
                <ul className="space-y-1.5 text-sm">
                  {preflight.checks.map((c) => {
                    const Icon = CHECK_ICON[c.status];
                    return (
                      <li key={c.id} className="flex gap-2">
                        <Icon
                          className={`mt-0.5 size-4 shrink-0 ${CHECK_TONE[c.status]}`}
                          aria-label={c.status}
                        />
                        <span>
                          <span className="font-medium">{humanize(c.id)}</span>:{" "}
                          {c.message}
                        </span>
                      </li>
                    );
                  })}
                </ul>
              </div>
            )}
          </Section>
          <Section title="Exploration requests">
            <JobList
              projectId={projectId}
              family="exploration"
              refreshKey={refresh}
              selectedId={selected?.job.id}
              onSelect={setSelected}
              emptyText="Submitted Studio requests appear here."
            />
          </Section>
        </div>
      </div>

      {selected && (
        <Section
          className="mt-4"
          title={`Request ${selected.job.id.slice(0, 8)}`}
          action={
            <div className="flex items-center gap-2">
              <JobStateBadge state={selected.job.state} />
              <JobControls
                projectId={projectId}
                job={selected.job}
                canRun={can("exploration.run")}
                onChanged={(j) => {
                  setSelected(j);
                  setRefresh((n) => n + 1);
                }}
              />
            </div>
          }
        >
          {!selected.workerAvailable && selected.job.state === "QUEUED" && (
            <EmptyState
              className="mb-3"
              title="Waiting for an exploration worker"
              description="The request is stored and will be picked up when a worker that handles exploration.run connects."
            />
          )}
          <LogView
            key={selected.job.id}
            projectId={projectId}
            jobId={selected.job.id}
            compact
          />
        </Section>
      )}
    </>
  );
}
