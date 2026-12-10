import { useEffect, useMemo, useState, type FormEvent } from "react";
import { KeyRound } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Select,
} from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import { formatDateTime, humanize } from "@/lib/format";
import { api, errorMessage } from "@/lib/session";
import type {
  AuthInteraction,
  DiscoveryInput,
  ProjectJob,
  StudioOptions,
} from "@/lib/types";
import { useEventStream } from "@/lib/useEventStream";
import { useLoad } from "@/lib/useLoad";
import { Section } from "./common";

const BROWSERS = ["CHROMIUM", "FIREFOX", "WEBKIT", "CHROME", "EDGE"] as const;
const DEVICES = ["DESKTOP", "MOBILE", "TABLET"] as const;

/** Starts application discovery directly (no AI): POST /api/v1/projects/{p}/discovery/requests. */
export function DiscoveryForm({
  projectId,
  onSubmitted,
}: {
  projectId: string;
  onSubmitted?: (job: ProjectJob) => void;
}) {
  const notify = useToast();
  const options = useLoad(
    () =>
      api.get<StudioOptions>(`/api/v1/projects/${projectId}/studio/options`),
    [projectId],
  );
  const o = options.data;
  const [form, setForm] = useState<DiscoveryInput | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!o || form) return;
    const env = o.environments.find((e) => e.isDefault) ?? o.environments[0];
    setForm({
      environmentId: env?.id ?? "",
      url: env?.baseUrl ?? "",
      browser: "CHROMIUM",
      device: "DESKTOP",
      headless: true,
      maxPages: 25,
      maxDepth: 3,
      mode: "READ_ONLY",
    });
  }, [o, form]);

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
  if (!o || !form) return null;
  const set = <K extends keyof DiscoveryInput>(k: K, v: DiscoveryInput[K]) =>
    setForm({ ...form, [k]: v });

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (!form) return;
    setBusy(true);
    setError(null);
    try {
      const body: DiscoveryInput = { ...form };
      if (!body.moduleName) delete body.moduleName;
      if (!body.authProfileId) delete body.authProfileId;
      const job = await api.post<ProjectJob>(
        `/api/v1/projects/${projectId}/discovery/requests`,
        body,
      );
      notify("success", `Discovery ${job.job.id.slice(0, 8)} queued`);
      onSubmitted?.(job);
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <form
      onSubmit={(e) => void submit(e)}
      aria-label="Discovery request"
      className="space-y-3"
    >
      <div className="grid gap-3 md:grid-cols-3">
        <Field label="Environment">
          <Select
            required
            value={form.environmentId}
            onChange={(e) => {
              const next = o.environments.find((x) => x.id === e.target.value);
              setForm({
                ...form,
                environmentId: e.target.value,
                url: next?.baseUrl ?? form.url,
                authProfileId: "",
                mode: "READ_ONLY",
              });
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
          hint="Optional: used only where the application shows no navigation"
        >
          <Input
            value={form.moduleName ?? ""}
            maxLength={200}
            onChange={(e) => set("moduleName", e.target.value)}
          />
        </Field>
        <Field
          label="Auth profile"
          hint="Manual profiles open a browser on the worker for you to sign in"
        >
          <Select
            value={form.authProfileId ?? ""}
            onChange={(e) => set("authProfileId", e.target.value)}
          >
            <option value="">None (anonymous)</option>
            {profiles.map((a) => (
              <option key={a.id} value={a.id}>
                {a.name} ({humanize(a.kind)})
              </option>
            ))}
          </Select>
        </Field>
        <Field label="Browser">
          <Select
            value={form.browser}
            onChange={(e) =>
              set("browser", e.target.value as DiscoveryInput["browser"])
            }
          >
            {BROWSERS.map((b) => (
              <option key={b} value={b}>
                {humanize(b)}
              </option>
            ))}
          </Select>
        </Field>
        <Field label="Device">
          <Select
            value={form.device}
            onChange={(e) =>
              set("device", e.target.value as DiscoveryInput["device"])
            }
          >
            {DEVICES.map((d) => (
              <option key={d} value={d}>
                {humanize(d)}
              </option>
            ))}
          </Select>
        </Field>
        <Field label="Max pages">
          <Input
            type="number"
            min={1}
            max={200}
            value={form.maxPages}
            onChange={(e) => set("maxPages", Number(e.target.value))}
          />
        </Field>
        <Field label="Max depth">
          <Input
            type="number"
            min={0}
            max={10}
            value={form.maxDepth}
            onChange={(e) => set("maxDepth", Number(e.target.value))}
          />
        </Field>
        <Field
          label="Mode"
          hint="Read-only never submits forms or clicks actions"
        >
          <Select
            value={form.mode}
            onChange={(e) =>
              set("mode", e.target.value as DiscoveryInput["mode"])
            }
          >
            <option value="READ_ONLY">Read-only</option>
            {env?.mutationAllowed && (
              <option value="MUTATION">Mutation (approved environment)</option>
            )}
          </Select>
        </Field>
      </div>
      <Checkbox
        label="Run headless (turn off only on a worker with a display, for debugging)"
        checked={form.headless}
        onChange={(e) => set("headless", e.target.checked)}
      />
      <ErrorText>{error}</ErrorText>
      <Button type="submit" disabled={busy || !form.environmentId}>
        Start discovery
      </Button>
    </form>
  );
}

const SIGN_IN_EVENTS = new Set([
  "auth.interaction_required",
  "auth.interaction_completed",
  "auth.interaction_cancelled",
  "auth.session_stored",
]);

/**
 * Shows pending manual sign-ins of the project's discovery jobs: the worker opened a visible browser at the sign-in
 * page; the person signs in there (Q-AI never automates MFA or CAPTCHA) and confirms here.
 */
export function SignInPrompts({
  projectId,
  canRun,
}: {
  projectId: string;
  canRun: boolean;
}) {
  const stream = useEventStream(projectId, {}, 100);
  const jobIds = useMemo(() => {
    const latest = new Map<string, string>();
    for (const e of stream.events)
      if (e.jobId && SIGN_IN_EVENTS.has(e.eventType))
        latest.set(e.jobId, e.eventType);
    return [...latest]
      .filter(([, t]) => t === "auth.interaction_required")
      .map(([id]) => id);
  }, [stream.events]);
  if (!canRun || jobIds.length === 0) return null;
  return (
    <div className="mb-4 space-y-2">
      {jobIds.map((id) => (
        <SignInPrompt key={id} projectId={projectId} jobId={id} />
      ))}
    </div>
  );
}

function SignInPrompt({
  projectId,
  jobId,
}: {
  projectId: string;
  jobId: string;
}) {
  const notify = useToast();
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);
  const interaction = useLoad(
    () =>
      api.get<AuthInteraction | null>(
        `/api/v1/projects/${projectId}/discovery/jobs/${jobId}/auth-interaction`,
      ),
    [projectId, jobId],
  );
  const i = interaction.data;
  if (done || !i || i.status !== "PENDING") return null;

  async function decide(action: "COMPLETE" | "CANCEL") {
    if (!i) return;
    setBusy(true);
    try {
      await api.post(
        `/api/v1/projects/${projectId}/discovery/jobs/${jobId}/auth-interaction/${i.id}`,
        { action },
      );
      notify(
        "success",
        action === "COMPLETE"
          ? "Sign-in confirmed; capturing the session"
          : "Sign-in cancelled",
      );
      setDone(true);
    } catch (err) {
      notify("error", errorMessage(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Section title="Sign-in needed" className="border-warning">
      <div className="flex flex-wrap items-start gap-3">
        <KeyRound className="mt-0.5 size-5 text-warning" aria-hidden />
        <div className="flex-1 space-y-1 text-sm">
          <p>
            Discovery {jobId.slice(0, 8)} is waiting for an authorized person to
            sign in
            {i.authProfileName ? ` as "${i.authProfileName}"` : ""} in the
            browser window the worker opened.
          </p>
          <p className="text-xs text-muted">
            Complete any MFA or CAPTCHA yourself; Q-AI never bypasses them. The
            session is encrypted into the credential vault. Expires{" "}
            {formatDateTime(i.expiresAt)}.
          </p>
        </div>
        <div className="flex gap-2">
          <Button
            size="sm"
            disabled={busy}
            onClick={() => void decide("COMPLETE")}
          >
            I have signed in
          </Button>
          <Button
            size="sm"
            variant="outline"
            disabled={busy}
            onClick={() => void decide("CANCEL")}
          >
            Cancel
          </Button>
        </div>
      </div>
    </Section>
  );
}
