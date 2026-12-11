import { useState } from "react";
import { Plus } from "lucide-react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable } from "@/components/ui/data-table";
import { Modal, useConfirm } from "@/components/ui/dialog";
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
import { formatDateTime, relativeTime } from "@/lib/format";
import {
  channelTarget,
  deliveryTone,
  newestSequence,
  parseRecipients,
  topicLabel,
  TOPIC_LABEL,
  TOPICS,
  type NotificationChannel,
  type NotificationChannelCreated,
  type NotificationChannelInput,
  type NotificationChannelKind,
  type NotificationDelivery,
  type NotificationInbox,
  type NotificationTopic,
} from "@/lib/notifications";
import { api } from "@/lib/session";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, Section } from "./common";

export function NotificationsPage() {
  return (
    <ProjectGate permission="project.read">
      {(p) => <Notifications projectId={p.id} />}
    </ProjectGate>
  );
}

function Notifications({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const canManage = permissions.has("project.update");
  const notify = useToast();
  const confirm = useConfirm();
  const action = useAction();
  const base = `/api/v1/projects/${projectId}/notifications`;
  const inbox = useLoad(
    () => api.get<NotificationInbox>(`${base}/inbox?limit=50`),
    [projectId],
  );
  const channels = useLoad(
    () => api.get<NotificationChannel[]>(`${base}/channels`),
    [projectId],
  );
  const deliveries = useLoad(
    () => api.get<NotificationDelivery[]>(`${base}/deliveries?limit=50`),
    [projectId],
  );
  const [editing, setEditing] = useState<NotificationChannel | "new" | null>(
    null,
  );
  const [secret, setSecret] = useState<NotificationChannelCreated | null>(null);

  const reload = () => {
    channels.reload();
    deliveries.reload();
  };
  const markAllRead = () => {
    const upTo = inbox.data ? newestSequence(inbox.data) : null;
    if (upTo === null) return;
    void action
      .run(() => api.post(`${base}/inbox/read`, { upTo }))
      .then((ok) => ok && inbox.reload());
  };
  const test = (c: NotificationChannel) =>
    void action
      .run(() => api.post(`${base}/channels/${c.id}/test`, {}))
      .then((ok) => {
        if (!ok) return;
        notify("success", "Test delivery queued; it is sent within seconds");
        deliveries.reload();
      });
  const rotate = async (c: NotificationChannel) => {
    if (
      !(await confirm({
        title: `Rotate the signing secret of "${c.name}"?`,
        message:
          "The receiver must switch to the new secret: deliveries from now on are signed with it.",
        confirmLabel: "Rotate",
      }))
    )
      return;
    await action.run(async () =>
      setSecret(
        await api.post<NotificationChannelCreated>(
          `${base}/channels/${c.id}/rotate-secret`,
          {},
        ),
      ),
    );
  };
  const toggle = (c: NotificationChannel) =>
    void action
      .run(() => api.put(`${base}/channels/${c.id}`, { enabled: !c.enabled }))
      .then((ok) => ok && channels.reload());
  const remove = async (c: NotificationChannel) => {
    if (
      !(await confirm({
        title: `Delete channel "${c.name}"?`,
        message: "Its queued and past deliveries are removed too.",
        confirmLabel: "Delete",
        destructive: true,
      }))
    )
      return;
    if (await action.run(() => api.del(`${base}/channels/${c.id}`))) {
      notify("success", "Channel deleted");
      reload();
    }
  };
  const retry = (d: NotificationDelivery) =>
    void action
      .run(() => api.post(`${base}/deliveries/${d.id}/retry`, {}))
      .then((ok) => ok && deliveries.reload());
  const channelName = (id?: string) =>
    channels.data?.find((c) => c.id === id)?.name ??
    (id ? "Deleted" : "CI callback");

  return (
    <>
      <PageTitle
        title="Notifications"
        description="Notable project events in the app, as signed webhooks and by e-mail: finished runs and generations, failed tests and jobs, exhausted AI budgets, application changes and repository inconsistencies."
      >
        {canManage && (
          <Button onClick={() => setEditing("new")}>
            <Plus className="size-4" aria-hidden /> New channel
          </Button>
        )}
      </PageTitle>
      <ErrorText>{action.error}</ErrorText>
      <div className="space-y-4">
        <Section
          title={`Inbox${inbox.data && inbox.data.unread > 0 ? ` (${inbox.data.unread} unread)` : ""}`}
          action={
            inbox.data && inbox.data.unread > 0 ? (
              <Button size="sm" variant="outline" onClick={markAllRead}>
                Mark all read
              </Button>
            ) : undefined
          }
        >
          {inbox.error && <ErrorText>{inbox.error}</ErrorText>}
          {inbox.data && inbox.data.items.length === 0 && (
            <EmptyState
              title="Nothing yet"
              description="Notifications appear here as notable events happen in this project."
            />
          )}
          <ul className="divide-y divide-border">
            {inbox.data?.items.map((n) => (
              <li key={n.id} className="flex items-start gap-3 py-2">
                <span
                  aria-label={n.read ? "Read" : "Unread"}
                  className={`mt-1.5 size-2 shrink-0 rounded-full ${n.read ? "bg-border" : "bg-info"}`}
                />
                <div className="min-w-0 flex-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <span className="font-medium">{n.title}</span>
                    <Badge
                      tone={
                        n.severity === "ERROR"
                          ? "danger"
                          : n.severity === "WARN"
                            ? "warning"
                            : "neutral"
                      }
                    >
                      {topicLabel(n.topic)}
                    </Badge>
                  </div>
                  <p className="text-sm text-muted">{n.body}</p>
                </div>
                <time
                  className="shrink-0 text-xs text-muted"
                  dateTime={n.createdAt}
                  title={formatDateTime(n.createdAt)}
                >
                  {relativeTime(n.createdAt)}
                </time>
              </li>
            ))}
          </ul>
        </Section>

        <Section title="Channels">
          <DataTable
            caption="Notification channels"
            rows={channels.data ?? null}
            loading={channels.loading}
            error={channels.error}
            rowKey={(c) => c.id}
            onRowClick={canManage ? (c) => setEditing(c) : undefined}
            empty={{
              title: "No channels",
              description:
                "A webhook receives signed JSON, an e-mail channel a short message, for the topics it subscribes to.",
            }}
            columns={[
              { key: "name", header: "Name", render: (c) => c.name },
              {
                key: "target",
                header: "Delivers to",
                render: (c) => (
                  <span className="flex flex-wrap items-center gap-2">
                    <Badge tone="neutral">
                      {c.kind === "EMAIL" ? "E-mail" : "Webhook"}
                    </Badge>
                    <code className="text-xs break-all">
                      {channelTarget(c)}
                    </code>
                  </span>
                ),
              },
              {
                key: "topics",
                header: "Topics",
                render: (c) => c.topics.map(topicLabel).join(", "),
              },
              {
                key: "enabled",
                header: "State",
                render: (c) => (
                  <Badge tone={c.enabled ? "success" : "neutral"}>
                    {c.enabled ? "Enabled" : "Disabled"}
                  </Badge>
                ),
              },
              {
                key: "last",
                header: "Last delivery",
                render: (c) =>
                  c.lastError ? (
                    <span className="text-danger">{c.lastError}</span>
                  ) : (
                    relativeTime(c.lastDeliveryAt)
                  ),
              },
              {
                key: "actions",
                header: "",
                render: (c) =>
                  canManage ? (
                    <div
                      className="flex gap-1"
                      onClick={(e) => e.stopPropagation()}
                    >
                      <Button size="sm" variant="ghost" onClick={() => test(c)}>
                        Test
                      </Button>
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => toggle(c)}
                      >
                        {c.enabled ? "Disable" : "Enable"}
                      </Button>
                      {c.kind === "WEBHOOK" && (
                        <Button
                          size="sm"
                          variant="ghost"
                          onClick={() => void rotate(c)}
                        >
                          Rotate secret
                        </Button>
                      )}
                      <Button
                        size="sm"
                        variant="ghost"
                        onClick={() => void remove(c)}
                      >
                        Delete
                      </Button>
                    </div>
                  ) : null,
              },
            ]}
          />
        </Section>

        <Section title="Recent deliveries">
          <DataTable
            caption="Recent deliveries"
            rows={deliveries.data ?? null}
            loading={deliveries.loading}
            error={deliveries.error}
            rowKey={(d) => d.id}
            empty={{
              title: "No deliveries",
              description:
                "Webhook and CI callback deliveries are listed here with their attempts.",
            }}
            columns={[
              {
                key: "when",
                header: "Queued",
                render: (d) => relativeTime(d.createdAt),
              },
              {
                key: "target",
                header: "Target",
                render: (d) => channelName(d.channelId),
              },
              {
                key: "topic",
                header: "Topic",
                render: (d) => topicLabel(d.topic),
              },
              {
                key: "state",
                header: "State",
                render: (d) => (
                  <Badge tone={deliveryTone(d.state)}>{d.state}</Badge>
                ),
              },
              {
                key: "attempts",
                header: "Attempts",
                render: (d) => `${d.attempts} / ${d.maxAttempts}`,
              },
              {
                key: "result",
                header: "Result",
                render: (d) =>
                  d.lastError ?? (d.lastStatus ? `HTTP ${d.lastStatus}` : "—"),
              },
              {
                key: "actions",
                header: "",
                render: (d) =>
                  canManage && d.state === "DEAD" ? (
                    <Button size="sm" variant="ghost" onClick={() => retry(d)}>
                      Retry
                    </Button>
                  ) : null,
              },
            ]}
          />
        </Section>
      </div>

      <ChannelDialog
        projectId={projectId}
        editing={editing}
        onClose={() => setEditing(null)}
        onCreated={(created) => {
          setEditing(null);
          if (created.signingSecret) setSecret(created);
          else notify("success", `Channel "${created.channel.name}" created`);
          reload();
        }}
        onSaved={() => {
          setEditing(null);
          reload();
        }}
      />
      <Modal
        open={secret !== null}
        title="Signing secret"
        onClose={() => setSecret(null)}
      >
        <div className="space-y-3 text-sm">
          <p>
            Copy it now: it is shown only once and stored encrypted. Each
            request to <strong>{secret?.channel.name}</strong> carries{" "}
            <code>X-Qai-Timestamp</code> and{" "}
            <code>X-Qai-Signature: sha256=…</code>, the hex HMAC-SHA256 of{" "}
            <code>timestamp + "." + body</code> with this secret. Reject
            requests whose signature does not match or whose timestamp is more
            than 5 minutes old.
          </p>
          <Input
            readOnly
            value={secret?.signingSecret ?? ""}
            className="font-mono"
          />
          <div className="flex justify-end gap-2">
            <Button
              variant="outline"
              onClick={() =>
                void navigator.clipboard
                  .writeText(secret?.signingSecret ?? "")
                  .then(() => notify("success", "Copied"))
              }
            >
              Copy
            </Button>
            <Button onClick={() => setSecret(null)}>Done</Button>
          </div>
        </div>
      </Modal>
    </>
  );
}

function ChannelDialog({
  projectId,
  editing,
  onClose,
  onCreated,
  onSaved,
}: {
  projectId: string;
  editing: NotificationChannel | "new" | null;
  onClose: () => void;
  onCreated: (created: NotificationChannelCreated) => void;
  onSaved: () => void;
}) {
  const action = useAction();
  const current = editing && editing !== "new" ? editing : null;
  const key = editing === null ? "closed" : current ? current.id : "new";
  return (
    <Modal
      open={editing !== null}
      title={current ? `Edit "${current.name}"` : "New notification channel"}
      onClose={onClose}
    >
      <ChannelForm
        key={key}
        initial={current}
        busy={action.busy}
        error={action.error}
        onCancel={onClose}
        onSubmit={(body) =>
          void action.run(async () => {
            const base = `/api/v1/projects/${projectId}/notifications/channels`;
            if (current) {
              await api.put(`${base}/${current.id}`, body);
              onSaved();
            } else
              onCreated(await api.post<NotificationChannelCreated>(base, body));
          })
        }
      />
    </Modal>
  );
}

function ChannelForm({
  initial,
  busy,
  error,
  onCancel,
  onSubmit,
}: {
  initial: NotificationChannel | null;
  busy: boolean;
  error: string | null;
  onCancel: () => void;
  onSubmit: (body: NotificationChannelInput) => void;
}) {
  const [name, setName] = useState(initial?.name ?? "");
  const [kind, setKind] = useState<NotificationChannelKind>(
    initial?.kind ?? "WEBHOOK",
  );
  const [url, setUrl] = useState(
    initial?.kind === "WEBHOOK" ? initial.url : "",
  );
  const [recipients, setRecipients] = useState(
    (initial?.recipients ?? []).join(", "),
  );
  const [topics, setTopics] = useState<NotificationTopic[]>(
    initial?.topics ?? ["TESTS_FAILED", "JOB_FAILED"],
  );
  const flip = (t: NotificationTopic) =>
    setTopics((x) => (x.includes(t) ? x.filter((y) => y !== t) : [...x, t]));
  return (
    <form
      className="space-y-4"
      onSubmit={(e) => {
        e.preventDefault();
        onSubmit(
          kind === "EMAIL"
            ? {
                name: name.trim(),
                ...(initial ? {} : { kind }),
                recipients: parseRecipients(recipients),
                topics,
              }
            : {
                name: name.trim(),
                ...(initial ? {} : { kind }),
                url: url.trim(),
                topics,
              },
        );
      }}
    >
      <Field label="Name">
        <Input
          value={name}
          onChange={(e) => setName(e.target.value)}
          required
          maxLength={100}
        />
      </Field>
      {!initial && (
        <Field
          label="Kind"
          hint="E-mail needs SMTP configured on the server (QAI_MAIL_HOST)"
        >
          <Select
            value={kind}
            onChange={(e) =>
              setKind(e.target.value as NotificationChannelKind)
            }
          >
            <option value="WEBHOOK">Webhook (signed JSON)</option>
            <option value="EMAIL">E-mail</option>
          </Select>
        </Field>
      )}
      {kind === "EMAIL" ? (
        <Field
          label="Recipients"
          hint="Up to 10 addresses, separated by commas or new lines"
        >
          <Textarea
            value={recipients}
            onChange={(e) => setRecipients(e.target.value)}
            required
            rows={3}
          />
        </Field>
      ) : (
        <Field
          label="URL"
          hint="http(s); must pass the project's network policy (checked again before each delivery)"
        >
          <Input
            type="url"
            value={url}
            onChange={(e) => setUrl(e.target.value)}
            required
            maxLength={2048}
          />
        </Field>
      )}
      <fieldset>
        <legend className="mb-1 text-sm font-medium">Topics</legend>
        <div className="grid gap-1 sm:grid-cols-2">
          {TOPICS.map((t) => (
            <Checkbox
              key={t}
              label={TOPIC_LABEL[t]}
              checked={topics.includes(t)}
              onChange={() => flip(t)}
            />
          ))}
        </div>
      </fieldset>
      <ErrorText>{error}</ErrorText>
      <div className="flex justify-end gap-2">
        <Button type="button" variant="outline" onClick={onCancel}>
          Cancel
        </Button>
        <Button type="submit" disabled={busy || topics.length === 0}>
          Save
        </Button>
      </div>
    </form>
  );
}
