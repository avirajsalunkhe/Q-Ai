import { useState, type FormEvent } from "react";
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
} from "@/components/ui/form";
import { api } from "@/lib/session";
import {
  AUTH_PROFILE_KINDS,
  type AuthProfile,
  type AuthProfileKind,
  type Credential,
  type CredentialKind,
  type Environment,
} from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

/** Credential kinds each profile kind accepts (enforced server-side too). */
export const COMPATIBLE_CREDENTIALS: Record<
  AuthProfileKind,
  readonly CredentialKind[]
> = {
  MANUAL_BROWSER: ["STORAGE_STATE"],
  USERNAME_PASSWORD: ["USERNAME_PASSWORD"],
  COOKIE_SESSION: ["STORAGE_STATE", "SERVICE_CREDENTIAL"],
  TOKEN: ["API_TOKEN", "API_KEY", "OAUTH_CLIENT"],
  STORAGE_STATE: ["STORAGE_STATE"],
};

export function AuthProfilesTab({ project, can }: TabProps) {
  const manage = can("auth_profile.manage") && project.status === "ACTIVE";
  const profiles = useLoad(
    () =>
      api.get<AuthProfile[]>(`/api/v1/projects/${project.id}/auth-profiles`),
    [project.id],
  );
  const environments = useLoad(
    () => api.get<Environment[]>(`/api/v1/projects/${project.id}/environments`),
    [project.id],
  );
  const credentials = useLoad(
    () => api.get<Credential[]>(`/api/v1/projects/${project.id}/credentials`),
    [project.id],
  );
  const action = useAction();
  const [name, setName] = useState("");
  const [environmentId, setEnvironmentId] = useState("");
  const [kind, setKind] = useState<AuthProfileKind>("USERNAME_PASSWORD");
  const [appRole, setAppRole] = useState("");
  const [credentialId, setCredentialId] = useState("");
  const [loginUrl, setLoginUrl] = useState("");
  const [requiresInteraction, setRequiresInteraction] = useState(false);

  const usable = (credentials.data ?? []).filter(
    (c) =>
      c.status === "ACTIVE" &&
      COMPATIBLE_CREDENTIALS[kind].includes(c.kind) &&
      (!c.environmentId || c.environmentId === environmentId),
  );
  const nameOf = <T extends { id: string; name: string }>(
    list: T[] | null,
    id?: string | null,
  ) => (id ? (list?.find((x) => x.id === id)?.name ?? id) : "—");

  async function create(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post(`/api/v1/projects/${project.id}/auth-profiles`, {
        name,
        environmentId,
        kind,
        appRole: appRole || null,
        credentialId: credentialId || null,
        loginUrl: loginUrl || null,
        requiresInteraction: kind === "MANUAL_BROWSER" || requiresInteraction,
      }),
    );
    if (ok) {
      setName("");
      setAppRole("");
      setCredentialId("");
      profiles.reload();
    }
  }

  return (
    <div className="space-y-4">
      <p className="text-muted text-xs">
        How automated runs sign in to the application under test. The app role
        is a role in the tested application (e.g. customer, admin), unrelated to
        Q-AI roles. Q-AI never bypasses MFA or CAPTCHA: profiles that need them
        pause the run for an authorized person.
      </p>
      <ErrorText>{profiles.error ?? action.error}</ErrorText>
      <Table
        head={[
          "Name",
          "Environment",
          "Kind",
          "App role",
          "Credential",
          "Interaction",
          "",
        ]}
      >
        {(profiles.data ?? []).map((p) => (
          <tr key={p.id}>
            <Td>{p.name}</Td>
            <Td>{nameOf(environments.data, p.environmentId)}</Td>
            <Td>{p.kind}</Td>
            <Td>{p.appRole ?? "—"}</Td>
            <Td>{nameOf(credentials.data, p.credentialId)}</Td>
            <Td>
              {p.requiresInteraction ? (
                <Badge tone="warning">pauses for user</Badge>
              ) : (
                "automatic"
              )}
            </Td>
            <Td>
              {manage && (
                <Button
                  size="sm"
                  variant="ghost"
                  disabled={action.busy}
                  onClick={() =>
                    void action
                      .run(() =>
                        api.del(
                          `/api/v1/projects/${project.id}/auth-profiles/${p.id}`,
                        ),
                      )
                      .then(profiles.reload)
                  }
                >
                  Delete
                </Button>
              )}
            </Td>
          </tr>
        ))}
      </Table>
      {manage && (
        <Card>
          <CardHeader>
            <CardTitle>Add auth profile</CardTitle>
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
              <Field label="Environment">
                <Select
                  required
                  value={environmentId}
                  onChange={(e) => setEnvironmentId(e.target.value)}
                >
                  <option value="">Choose…</option>
                  {(environments.data ?? []).map((e) => (
                    <option key={e.id} value={e.id}>
                      {e.name}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Kind">
                <Select
                  value={kind}
                  onChange={(e) => {
                    setKind(e.target.value as AuthProfileKind);
                    setCredentialId("");
                  }}
                >
                  {AUTH_PROFILE_KINDS.map((k) => (
                    <option key={k} value={k}>
                      {k}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Tested-app role" hint="e.g. customer, store-admin">
                <Input
                  maxLength={100}
                  value={appRole}
                  onChange={(e) => setAppRole(e.target.value)}
                />
              </Field>
              <Field
                label="Credential"
                hint={
                  kind === "MANUAL_BROWSER"
                    ? "Optional: a saved storage state to reuse after a manual sign-in."
                    : undefined
                }
              >
                <Select
                  required={kind !== "MANUAL_BROWSER"}
                  value={credentialId}
                  onChange={(e) => setCredentialId(e.target.value)}
                >
                  <option value="">
                    {kind === "MANUAL_BROWSER" ? "None" : "Choose…"}
                  </option>
                  {usable.map((c) => (
                    <option key={c.id} value={c.id}>
                      {c.name} ({c.kind})
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Login URL">
                <Input
                  type="url"
                  value={loginUrl}
                  onChange={(e) => setLoginUrl(e.target.value)}
                />
              </Field>
              <div className="md:col-span-2">
                <Checkbox
                  label="Requires interaction (MFA, CAPTCHA, SSO approval): pause runs for an authorized user"
                  checked={kind === "MANUAL_BROWSER" || requiresInteraction}
                  disabled={kind === "MANUAL_BROWSER"}
                  onChange={(e) => setRequiresInteraction(e.target.checked)}
                />
              </div>
              <div className="md:col-span-2">
                <Button type="submit" disabled={action.busy}>
                  Save auth profile
                </Button>
              </div>
            </form>
          </CardContent>
        </Card>
      )}
    </div>
  );
}
