import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { useAuth } from "@/auth/AuthContext";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  Checkbox,
  ErrorText,
  Field,
  Input,
  Table,
  Td,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type {
  CreatedUser,
  OneTimeLink,
  Page,
  Role,
  User,
  UserStatus,
} from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";

const PAGE_SIZE = 25;

export function statusTone(
  status: UserStatus,
): "success" | "warning" | "danger" | "neutral" {
  if (status === "ACTIVE") return "success";
  if (status === "PENDING") return "warning";
  return status === "DISABLED" ? "neutral" : "danger";
}

/** One-time links are shown once, to hand over out of band; they are never retrievable again. */
function LinkBox({
  title,
  link,
  onClose,
}: {
  title: string;
  link: OneTimeLink;
  onClose: () => void;
}) {
  return (
    <Card className="mb-4 border-warning">
      <CardContent className="space-y-2 pt-4">
        <p className="font-semibold">{title}</p>
        <p className="text-muted text-xs">
          Single use, valid until {new Date(link.expiresAt).toLocaleString()}.
          Send it to the user through a trusted channel; it is not shown again.
        </p>
        <Input readOnly value={link.url} onFocus={(e) => e.target.select()} />
        <div className="flex gap-2">
          <Button
            size="sm"
            onClick={() => void navigator.clipboard.writeText(link.url)}
          >
            Copy
          </Button>
          <Button size="sm" variant="outline" onClick={onClose}>
            Done
          </Button>
        </div>
      </CardContent>
    </Card>
  );
}

function GlobalRolesEditor({
  user,
  roles,
  onDone,
}: {
  user: User;
  roles: Role[];
  onDone: () => void;
}) {
  const current = useLoad(
    () => api.get<{ roles: string[] }>(`/api/v1/users/${user.id}/global-roles`),
    [user.id],
  );
  const [selected, setSelected] = useState<Set<string> | null>(null);
  const action = useAction();
  const chosen = selected ?? new Set(current.data?.roles ?? []);

  function toggle(code: string, on: boolean) {
    const next = new Set(chosen);
    if (on) next.add(code);
    else next.delete(code);
    setSelected(next);
  }

  return (
    <div className="space-y-2 rounded-md border border-border p-3">
      <p className="text-xs font-semibold">Global roles of {user.email}</p>
      {roles
        .filter((r) => r.scope === "GLOBAL")
        .map((r) => (
          <Checkbox
            key={r.code}
            label={`${r.name} (${r.code})`}
            checked={chosen.has(r.code)}
            onChange={(e) => toggle(r.code, e.target.checked)}
          />
        ))}
      <ErrorText>{current.error ?? action.error}</ErrorText>
      <div className="flex gap-2">
        <Button
          size="sm"
          disabled={action.busy || current.loading}
          onClick={() =>
            void action
              .run(() =>
                api.put(`/api/v1/users/${user.id}/global-roles`, {
                  roles: [...chosen],
                }),
              )
              .then((ok) => ok && onDone())
          }
        >
          Save roles
        </Button>
        <Button size="sm" variant="outline" onClick={onDone}>
          Cancel
        </Button>
      </div>
    </div>
  );
}

export function UsersPage() {
  const { user: me, hasGlobal } = useAuth();
  const [page, setPage] = useState(0);
  const users = useLoad(
    () => api.get<Page<User>>(`/api/v1/users?page=${page}&size=${PAGE_SIZE}`),
    [page],
  );
  const canManageRoles = hasGlobal("role.manage");
  const roles = useLoad(
    () =>
      canManageRoles ? api.get<Role[]>("/api/v1/roles") : Promise.resolve([]),
    [canManageRoles],
  );
  const action = useAction();
  const [email, setEmail] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [link, setLink] = useState<{ title: string; link: OneTimeLink } | null>(
    null,
  );
  const [editingRoles, setEditingRoles] = useState<string | null>(null);

  async function create(event: FormEvent) {
    event.preventDefault();
    await action.run(async () => {
      const created = await api.post<CreatedUser>("/api/v1/users", {
        email,
        displayName,
      });
      setLink({
        title: `Activation link for ${created.user.email}`,
        link: created.activationLink,
      });
      setEmail("");
      setDisplayName("");
      users.reload();
    });
  }

  const totalPages = users.data
    ? Math.max(1, Math.ceil(users.data.total / PAGE_SIZE))
    : 1;

  return (
    <>
      <PageTitle title="Users" />
      {link && (
        <LinkBox
          title={link.title}
          link={link.link}
          onClose={() => setLink(null)}
        />
      )}
      <Card className="mb-4">
        <CardHeader>
          <CardTitle>Invite a user</CardTitle>
        </CardHeader>
        <CardContent>
          <form
            className="flex flex-wrap items-end gap-3"
            onSubmit={(e) => void create(e)}
          >
            <Field label="E-mail">
              <Input
                type="email"
                required
                maxLength={320}
                value={email}
                onChange={(e) => setEmail(e.target.value)}
              />
            </Field>
            <Field label="Display name">
              <Input
                required
                maxLength={200}
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
              />
            </Field>
            <Button type="submit" disabled={action.busy}>
              Create and get activation link
            </Button>
          </form>
        </CardContent>
      </Card>
      <ErrorText>{users.error ?? action.error}</ErrorText>
      <Table head={["Name", "E-mail", "Status", "Last sign-in", "Actions"]}>
        {(users.data?.items ?? []).map((u) => (
          <tr key={u.id}>
            <Td>{u.displayName}</Td>
            <Td>{u.email}</Td>
            <Td>
              <Badge tone={statusTone(u.status)}>{u.status}</Badge>
            </Td>
            <Td>
              {u.lastLoginAt ? new Date(u.lastLoginAt).toLocaleString() : "—"}
            </Td>
            <Td className="space-y-2">
              <div className="flex flex-wrap gap-2">
                {u.status === "DISABLED" ? (
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={action.busy}
                    onClick={() =>
                      void action
                        .run(() => api.post(`/api/v1/users/${u.id}/reactivate`))
                        .then(users.reload)
                    }
                  >
                    Reactivate
                  </Button>
                ) : (
                  u.id !== me?.id && (
                    <Button
                      size="sm"
                      variant="outline"
                      disabled={action.busy}
                      onClick={() =>
                        void action
                          .run(() =>
                            api.post(`/api/v1/users/${u.id}/deactivate`),
                          )
                          .then(users.reload)
                      }
                    >
                      Deactivate
                    </Button>
                  )
                )}
                {u.status !== "DISABLED" && u.status !== "PENDING" && (
                  <Button
                    size="sm"
                    variant="outline"
                    disabled={action.busy}
                    onClick={() =>
                      void action.run(async () => {
                        const reset = await api.post<OneTimeLink>(
                          `/api/v1/users/${u.id}/password-reset-link`,
                        );
                        setLink({
                          title: `Password reset link for ${u.email}`,
                          link: reset,
                        });
                      })
                    }
                  >
                    Reset link
                  </Button>
                )}
                {canManageRoles && (
                  <Button
                    size="sm"
                    variant="ghost"
                    onClick={() => setEditingRoles(u.id)}
                  >
                    Global roles
                  </Button>
                )}
              </div>
              {editingRoles === u.id && (
                <GlobalRolesEditor
                  user={u}
                  roles={roles.data ?? []}
                  onDone={() => setEditingRoles(null)}
                />
              )}
            </Td>
          </tr>
        ))}
      </Table>
      <div className="mt-3 flex items-center gap-2 text-sm">
        <Button
          size="sm"
          variant="outline"
          disabled={page === 0}
          onClick={() => setPage((p) => p - 1)}
        >
          Previous
        </Button>
        <span>
          Page {page + 1} of {totalPages}
        </span>
        <Button
          size="sm"
          variant="outline"
          disabled={page + 1 >= totalPages}
          onClick={() => setPage((p) => p + 1)}
        >
          Next
        </Button>
      </div>
    </>
  );
}
