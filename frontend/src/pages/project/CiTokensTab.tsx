import { useState } from "react";
import { Copy } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/dialog";
import { DataTable } from "@/components/ui/data-table";
import { ErrorText, Field, Input, Notice } from "@/components/ui/form";
import { useToast } from "@/components/ui/toast";
import type { CiTokenCreated, CiTokenView } from "@/lib/executions";
import { formatDateTime, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

/**
 * Project CI tokens: pipelines start runs and poll results with X-Qai-Ci-Token. A token is shown once, stored
 * hashed, limited to this project's execution endpoints and revocable.
 */
export function CiTokensTab({ project, can }: TabProps) {
  const editable = can("project.update") && project.status === "ACTIVE";
  const notify = useToast();
  const confirm = useConfirm();
  const action = useAction();
  const [name, setName] = useState("");
  const [days, setDays] = useState("90");
  const [created, setCreated] = useState<string | null>(null);
  const base = `/api/v1/projects/${project.id}/ci-tokens`;
  const tokens = useLoad(() => api.get<CiTokenView[]>(base), [project.id]);

  const create = () =>
    action.run(async () => {
      const r = await api.post<CiTokenCreated>(base, {
        name: name.trim(),
        expiresInDays: days.trim() === "" ? undefined : Number(days),
      });
      setCreated(r.token);
      setName("");
      tokens.reload();
    });
  const revoke = async (t: CiTokenView) => {
    if (
      !(await confirm({
        title: `Revoke "${t.name}"?`,
        message: "Pipelines using this token are refused from now on.",
        confirmLabel: "Revoke",
        destructive: true,
      }))
    )
      return;
    if (await action.run(() => api.del(`${base}/${t.id}`))) {
      notify("success", "Token revoked");
      tokens.reload();
    }
  };
  const copy = async () => {
    if (!created) return;
    await navigator.clipboard.writeText(created);
    notify("success", "Token copied");
  };

  return (
    <div className="space-y-4">
      <p className="text-sm text-muted">
        CI pipelines start runs with <code>POST /api/v1/ci/executions</code>,
        poll <code>GET /api/v1/ci/executions/&#123;runId&#125;</code> and
        download <code>…/junit.xml</code>, sending the token in the{" "}
        <code>X-Qai-Ci-Token</code> header. See docs/CI.md for GitHub Actions
        and GitLab CI examples.
      </p>
      {created && (
        <Notice>
          <span className="block font-medium">
            Copy the token now; it is not shown again.
          </span>
          <span className="mt-1 flex items-center gap-2">
            <code className="break-all text-xs">{created}</code>
            <Button size="sm" variant="outline" onClick={() => void copy()}>
              <Copy className="size-3.5" aria-hidden /> Copy
            </Button>
          </span>
        </Notice>
      )}
      {editable && (
        <form
          className="flex flex-wrap items-end gap-3"
          onSubmit={(e) => {
            e.preventDefault();
            void create();
          }}
        >
          <Field label="Name">
            <Input
              value={name}
              onChange={(e) => setName(e.target.value)}
              required
              maxLength={100}
              placeholder="e.g. github-main"
            />
          </Field>
          <Field label="Expires in (days)" hint="1-730; blank = never">
            <Input
              type="number"
              min={1}
              max={730}
              value={days}
              onChange={(e) => setDays(e.target.value)}
            />
          </Field>
          <Button type="submit" disabled={action.busy || !name.trim()}>
            Create token
          </Button>
        </form>
      )}
      <ErrorText>{action.error}</ErrorText>
      <DataTable
        caption="CI tokens"
        rows={tokens.data}
        loading={tokens.loading}
        error={tokens.error}
        rowKey={(t) => t.id}
        empty={{
          title: "No CI tokens",
          description: "Create one for each pipeline that runs tests.",
        }}
        columns={[
          { key: "name", header: "Name", render: (t) => t.name },
          {
            key: "prefix",
            header: "Token",
            render: (t) => <code className="text-xs">{t.prefix}…</code>,
          },
          {
            key: "state",
            header: "State",
            render: (t) => {
              const expired =
                t.expiresAt !== undefined &&
                new Date(t.expiresAt).getTime() < Date.now();
              return t.revokedAt ? (
                <Badge tone="neutral">Revoked</Badge>
              ) : expired ? (
                <Badge tone="warning">Expired</Badge>
              ) : (
                <Badge tone="success">Active</Badge>
              );
            },
          },
          {
            key: "used",
            header: "Last used",
            render: (t) => relativeTime(t.lastUsedAt),
          },
          {
            key: "expires",
            header: "Expires",
            render: (t) =>
              t.expiresAt ? formatDateTime(t.expiresAt) : "Never",
          },
          {
            key: "actions",
            header: "",
            render: (t) =>
              editable && !t.revokedAt ? (
                <Button
                  size="sm"
                  variant="ghost"
                  onClick={() => void revoke(t)}
                >
                  Revoke
                </Button>
              ) : null,
          },
        ]}
      />
    </div>
  );
}
