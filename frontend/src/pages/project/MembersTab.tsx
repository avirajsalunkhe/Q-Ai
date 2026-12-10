import { useState, type FormEvent } from "react";
import { useAuth } from "@/auth/AuthContext";
import { Button } from "@/components/ui/button";
import {
  ErrorText,
  Field,
  Input,
  Select,
  Table,
  Td,
} from "@/components/ui/form";
import { api } from "@/lib/session";
import type { Page, ProjectMember, Role, User } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import type { TabProps } from "./ProjectDetailPage";

export function MembersTab({ project, can }: TabProps) {
  const { user: me, hasGlobal } = useAuth();
  const manage = can("member.manage") && project.status === "ACTIVE";
  const members = useLoad(
    () => api.get<ProjectMember[]>(`/api/v1/projects/${project.id}/members`),
    [project.id],
  );
  const roles = useLoad(() => api.get<Role[]>("/api/v1/roles"), []);
  // Picking users from a list needs user.manage; project admins without it enter the user id.
  const canListUsers = hasGlobal("user.manage");
  const users = useLoad(
    () =>
      canListUsers && manage
        ? api.get<Page<User>>("/api/v1/users?size=100")
        : Promise.resolve(null),
    [canListUsers, manage],
  );
  const projectRoles = (roles.data ?? []).filter((r) => r.scope === "PROJECT");
  const action = useAction();
  const [userId, setUserId] = useState("");
  const [role, setRole] = useState("VIEWER");

  async function put(id: string, roleCode: string) {
    const ok = await action.run(() =>
      api.put(`/api/v1/projects/${project.id}/members/${id}`, {
        role: roleCode,
      }),
    );
    if (ok) members.reload();
  }

  async function add(event: FormEvent) {
    event.preventDefault();
    await put(userId.trim(), role);
    setUserId("");
  }

  return (
    <div className="space-y-4">
      <ErrorText>{members.error ?? action.error}</ErrorText>
      <Table head={["Member", "E-mail", "Role", ""]}>
        {(members.data ?? []).map((m) => (
          <tr key={m.userId}>
            <Td>{m.displayName ?? m.userId}</Td>
            <Td>{m.email}</Td>
            <Td>
              {manage ? (
                <Select
                  aria-label={`Role of ${m.email ?? m.userId}`}
                  value={m.role}
                  disabled={action.busy}
                  onChange={(e) => void put(m.userId, e.target.value)}
                >
                  {projectRoles.map((r) => (
                    <option key={r.code} value={r.code}>
                      {r.name}
                    </option>
                  ))}
                </Select>
              ) : (
                m.role
              )}
            </Td>
            <Td>
              {manage && m.userId !== me?.id && (
                <Button
                  size="sm"
                  variant="ghost"
                  disabled={action.busy}
                  onClick={() =>
                    void action
                      .run(() =>
                        api.del(
                          `/api/v1/projects/${project.id}/members/${m.userId}`,
                        ),
                      )
                      .then(members.reload)
                  }
                >
                  Remove
                </Button>
              )}
            </Td>
          </tr>
        ))}
      </Table>
      {manage && (
        <form
          className="flex flex-wrap items-end gap-3"
          onSubmit={(e) => void add(e)}
        >
          <Field label="User">
            {users.data ? (
              <Select
                required
                value={userId}
                onChange={(e) => setUserId(e.target.value)}
              >
                <option value="">Choose a user…</option>
                {users.data.items
                  .filter(
                    (u) => !(members.data ?? []).some((m) => m.userId === u.id),
                  )
                  .map((u) => (
                    <option key={u.id} value={u.id}>
                      {u.displayName} ({u.email})
                    </option>
                  ))}
              </Select>
            ) : (
              <Input
                required
                placeholder="User id"
                value={userId}
                onChange={(e) => setUserId(e.target.value)}
              />
            )}
          </Field>
          <Field label="Role">
            <Select value={role} onChange={(e) => setRole(e.target.value)}>
              {projectRoles.map((r) => (
                <option key={r.code} value={r.code}>
                  {r.name}
                </option>
              ))}
            </Select>
          </Field>
          <Button type="submit" disabled={action.busy}>
            Add member
          </Button>
        </form>
      )}
    </div>
  );
}
