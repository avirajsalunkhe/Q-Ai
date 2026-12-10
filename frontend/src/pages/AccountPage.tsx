import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { useAuth } from "@/auth/AuthContext";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  ErrorText,
  Field,
  Input,
  Notice,
  Table,
  Td,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type { User, UserSession } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";

export function AccountPage() {
  const { user, setUser, logout } = useAuth();
  const sessions = useLoad(
    () => api.get<UserSession[]>("/api/v1/auth/sessions"),
    [],
  );
  const profile = useAction();
  const password = useAction();
  const revoke = useAction();
  const [displayName, setDisplayName] = useState(user?.displayName ?? "");
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [notice, setNotice] = useState<string | null>(null);

  async function saveProfile(event: FormEvent) {
    event.preventDefault();
    await profile.run(async () => {
      setUser(await api.patch<User>("/api/v1/me", { displayName }));
      setNotice("Profile saved.");
    });
  }

  async function changePassword(event: FormEvent) {
    event.preventDefault();
    const ok = await password.run(() =>
      api.put("/api/v1/me/password", {
        currentPassword: current,
        newPassword: next,
      }),
    );
    setCurrent("");
    setNext("");
    // Changing the password ends every session, including this one.
    if (ok) await logout();
  }

  return (
    <>
      <PageTitle title="My account" />
      <Notice>{notice}</Notice>
      <div className="grid gap-4 md:grid-cols-2">
        <Card>
          <CardHeader>
            <CardTitle>Profile</CardTitle>
          </CardHeader>
          <CardContent>
            <form className="space-y-3" onSubmit={(e) => void saveProfile(e)}>
              <Field label="E-mail">
                <Input value={user?.email ?? ""} disabled />
              </Field>
              <Field label="Display name">
                <Input
                  required
                  maxLength={200}
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                />
              </Field>
              <ErrorText>{profile.error}</ErrorText>
              <Button type="submit" disabled={profile.busy}>
                Save
              </Button>
            </form>
          </CardContent>
        </Card>
        <Card>
          <CardHeader>
            <CardTitle>Change password</CardTitle>
          </CardHeader>
          <CardContent>
            <form
              className="space-y-3"
              onSubmit={(e) => void changePassword(e)}
            >
              <Field label="Current password">
                <Input
                  type="password"
                  autoComplete="current-password"
                  required
                  value={current}
                  onChange={(e) => setCurrent(e.target.value)}
                />
              </Field>
              <Field
                label="New password"
                hint="12–128 characters. You will be signed out everywhere."
              >
                <Input
                  type="password"
                  autoComplete="new-password"
                  minLength={12}
                  maxLength={128}
                  required
                  value={next}
                  onChange={(e) => setNext(e.target.value)}
                />
              </Field>
              <ErrorText>{password.error}</ErrorText>
              <Button type="submit" disabled={password.busy}>
                Change password
              </Button>
            </form>
          </CardContent>
        </Card>
      </div>
      <Card className="mt-4">
        <CardHeader>
          <CardTitle>Active sessions</CardTitle>
        </CardHeader>
        <CardContent>
          <ErrorText>{sessions.error ?? revoke.error}</ErrorText>
          <Table head={["Started", "Last activity", "Expires", "Client", ""]}>
            {(sessions.data ?? []).map((s) => (
              <tr key={s.id}>
                <Td>{new Date(s.createdAt).toLocaleString()}</Td>
                <Td>{new Date(s.lastRefreshedAt).toLocaleString()}</Td>
                <Td>{new Date(s.expiresAt).toLocaleString()}</Td>
                <Td className="max-w-64 truncate">
                  {s.clientIp} {s.userAgent}
                </Td>
                <Td>
                  {s.current ? (
                    <Badge tone="success">This session</Badge>
                  ) : (
                    <Button
                      size="sm"
                      variant="outline"
                      disabled={revoke.busy}
                      onClick={() =>
                        void revoke
                          .run(() => api.del(`/api/v1/auth/sessions/${s.id}`))
                          .then(sessions.reload)
                      }
                    >
                      Sign out
                    </Button>
                  )}
                </Td>
              </tr>
            ))}
          </Table>
        </CardContent>
      </Card>
    </>
  );
}
