import { useState, type FormEvent } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  ErrorText,
  Field,
  Input,
  Select,
  Table,
  Td,
  Textarea,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import {
  CREDENTIAL_KINDS,
  type Credential,
  type CredentialKind,
  type Environment,
} from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

/** Secret inputs are write-only: values are sent once and only a masked display ever comes back. */
function SecretInput({
  kind,
  value,
  onChange,
}: {
  kind: CredentialKind;
  value: string;
  onChange: (v: string) => void;
}) {
  if (
    kind === "STORAGE_STATE" ||
    kind === "OAUTH_CLIENT" ||
    kind === "SERVICE_CREDENTIAL"
  ) {
    return (
      <Textarea
        required
        spellCheck={false}
        autoComplete="off"
        className="font-mono"
        value={value}
        onChange={(e) => onChange(e.target.value)}
      />
    );
  }
  return (
    <Input
      type="password"
      required
      autoComplete="new-password"
      value={value}
      onChange={(e) => onChange(e.target.value)}
    />
  );
}

function RotateForm({
  credential,
  onDone,
}: {
  credential: Credential;
  onDone: () => void;
}) {
  const [secret, setSecret] = useState("");
  const action = useAction();

  async function submit(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post(
        `/api/v1/projects/${credential.projectId}/credentials/${credential.id}/rotate`,
        { secret },
      ),
    );
    setSecret("");
    if (ok) onDone();
  }

  return (
    <form className="mt-2 space-y-2" onSubmit={(e) => void submit(e)}>
      <Field label={`New secret for ${credential.name}`}>
        <SecretInput
          kind={credential.kind}
          value={secret}
          onChange={setSecret}
        />
      </Field>
      <ErrorText>{action.error}</ErrorText>
      <div className="flex gap-2">
        <Button size="sm" type="submit" disabled={action.busy}>
          Rotate
        </Button>
        <Button size="sm" type="button" variant="outline" onClick={onDone}>
          Cancel
        </Button>
      </div>
    </form>
  );
}

export function CredentialsTab({ project, can }: TabProps) {
  const manage = can("credential.manage") && project.status === "ACTIVE";
  const credentials = useLoad(
    () => api.get<Credential[]>(`/api/v1/projects/${project.id}/credentials`),
    [project.id],
  );
  const environments = useLoad(
    () => api.get<Environment[]>(`/api/v1/projects/${project.id}/environments`),
    [project.id],
  );
  const envName = (id?: string | null) =>
    id
      ? (environments.data?.find((e) => e.id === id)?.name ?? id)
      : "All environments";
  const action = useAction();
  const [rotating, setRotating] = useState<string | null>(null);
  const [name, setName] = useState("");
  const [kind, setKind] = useState<CredentialKind>("USERNAME_PASSWORD");
  const [username, setUsername] = useState("");
  const [provider, setProvider] = useState("");
  const [environmentId, setEnvironmentId] = useState("");
  const [secret, setSecret] = useState("");

  async function create(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post(`/api/v1/projects/${project.id}/credentials`, {
        name,
        kind,
        username: username || null,
        provider: provider || null,
        environmentId: environmentId || null,
        secret,
      }),
    );
    // Clear the secret from memory whether or not the request succeeded.
    setSecret("");
    if (ok) {
      setName("");
      setUsername("");
      setProvider("");
      credentials.reload();
    }
  }

  return (
    <div className="space-y-4">
      <p className="text-muted text-xs">
        Secrets are encrypted with the platform master key and are never shown
        again after saving. Only automation workers running an authorized job
        can use them, and every use is audited.
      </p>
      <ErrorText>{credentials.error ?? action.error}</ErrorText>
      <Table
        head={[
          "Name",
          "Kind",
          "Username",
          "Secret",
          "Scope",
          "Version",
          "Status",
          "",
        ]}
      >
        {(credentials.data ?? []).map((c) => (
          <tr key={c.id}>
            <Td>{c.name}</Td>
            <Td>{c.kind}</Td>
            <Td>{c.username ?? "—"}</Td>
            <Td className="font-mono" aria-label="masked secret">
              {c.maskedSecret}
            </Td>
            <Td>{envName(c.environmentId)}</Td>
            <Td>v{c.secretVersion}</Td>
            <Td>
              <Badge tone={c.status === "ACTIVE" ? "success" : "neutral"}>
                {c.status}
              </Badge>
            </Td>
            <Td>
              {manage && c.status === "ACTIVE" && (
                <div className="flex gap-2">
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => setRotating(c.id)}
                  >
                    Rotate
                  </Button>
                  <Button
                    size="sm"
                    variant="ghost"
                    disabled={action.busy}
                    onClick={() =>
                      void action
                        .run(() =>
                          api.post(
                            `/api/v1/projects/${project.id}/credentials/${c.id}/revoke`,
                          ),
                        )
                        .then(credentials.reload)
                    }
                  >
                    Revoke
                  </Button>
                </div>
              )}
              {rotating === c.id && (
                <RotateForm
                  credential={c}
                  onDone={() => {
                    setRotating(null);
                    credentials.reload();
                  }}
                />
              )}
            </Td>
          </tr>
        ))}
      </Table>
      {manage && (
        <Card>
          <CardHeader>
            <CardTitle>Add credential</CardTitle>
          </CardHeader>
          <CardContent>
            <form
              className="grid gap-3 md:grid-cols-2"
              onSubmit={(e) => void create(e)}
            >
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
                  onChange={(e) => setKind(e.target.value as CredentialKind)}
                >
                  {CREDENTIAL_KINDS.map((k) => (
                    <option key={k} value={k}>
                      {k}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field
                label="Username / client id"
                hint="Not secret; shown in lists."
              >
                <Input
                  maxLength={320}
                  autoComplete="off"
                  value={username}
                  onChange={(e) => setUsername(e.target.value)}
                />
              </Field>
              <Field label="Provider" hint="Optional, e.g. okta, openai">
                <Input
                  maxLength={64}
                  value={provider}
                  onChange={(e) => setProvider(e.target.value)}
                />
              </Field>
              <Field label="Environment">
                <Select
                  value={environmentId}
                  onChange={(e) => setEnvironmentId(e.target.value)}
                >
                  <option value="">All environments</option>
                  {(environments.data ?? []).map((e) => (
                    <option key={e.id} value={e.id}>
                      {e.name}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Secret" hint="Write-only.">
                <SecretInput kind={kind} value={secret} onChange={setSecret} />
              </Field>
              <div className="md:col-span-2">
                <Button type="submit" disabled={action.busy}>
                  Save credential
                </Button>
              </div>
            </form>
          </CardContent>
        </Card>
      )}
    </div>
  );
}
