import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { Checkbox, ErrorText, Field, Input } from "@/components/ui/form";
import { api } from "@/lib/session";
import type { Permission, Role } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";

function PermissionPicker({
  catalog,
  selected,
  onChange,
}: {
  catalog: Permission[];
  selected: ReadonlySet<string>;
  onChange: (next: Set<string>) => void;
}) {
  return (
    <div className="grid gap-1 sm:grid-cols-2">
      {catalog
        .filter((p) => p.scope === "PROJECT")
        .map((p) => (
          <Checkbox
            key={p.code}
            label={p.code}
            title={p.description}
            checked={selected.has(p.code)}
            onChange={(e) => {
              const next = new Set(selected);
              if (e.target.checked) next.add(p.code);
              else next.delete(p.code);
              onChange(next);
            }}
          />
        ))}
    </div>
  );
}

function RoleCard({
  role,
  catalog,
  onChanged,
}: {
  role: Role;
  catalog: Permission[];
  onChanged: () => void;
}) {
  const [editing, setEditing] = useState<Set<string> | null>(null);
  const action = useAction();
  const editable = role.scope === "PROJECT";

  return (
    <Card>
      <CardHeader>
        <CardTitle>
          {role.name}{" "}
          <span className="text-muted font-normal">({role.code})</span>
        </CardTitle>
        <div className="flex gap-1">
          <Badge>{role.scope}</Badge>
          {role.system && <Badge tone="warning">built-in</Badge>}
        </div>
      </CardHeader>
      <CardContent className="space-y-2">
        {role.description && <p className="text-muted">{role.description}</p>}
        {editing ? (
          <>
            <PermissionPicker
              catalog={catalog}
              selected={editing}
              onChange={setEditing}
            />
            <div className="flex gap-2">
              <Button
                size="sm"
                disabled={action.busy}
                onClick={() =>
                  void action
                    .run(() =>
                      api.put(`/api/v1/roles/${role.code}/permissions`, {
                        permissions: [...editing],
                      }),
                    )
                    .then((ok) => {
                      if (ok) {
                        setEditing(null);
                        onChanged();
                      }
                    })
                }
              >
                Save
              </Button>
              <Button
                size="sm"
                variant="outline"
                onClick={() => setEditing(null)}
              >
                Cancel
              </Button>
            </div>
          </>
        ) : (
          <p className="text-xs break-words">
            {role.scope === "GLOBAL" && role.code === "SUPER_ADMIN"
              ? "All permissions (implicit)."
              : role.permissions.join(", ") || "No permissions"}
          </p>
        )}
        <ErrorText>{action.error}</ErrorText>
        {editable && !editing && (
          <div className="flex gap-2">
            <Button
              size="sm"
              variant="outline"
              onClick={() => setEditing(new Set(role.permissions))}
            >
              Edit permissions
            </Button>
            {!role.system && (
              <Button
                size="sm"
                variant="ghost"
                disabled={action.busy}
                onClick={() =>
                  void action
                    .run(() => api.del(`/api/v1/roles/${role.code}`))
                    .then((ok) => ok && onChanged())
                }
              >
                Delete
              </Button>
            )}
          </div>
        )}
      </CardContent>
    </Card>
  );
}

export function RolesPage() {
  const roles = useLoad(() => api.get<Role[]>("/api/v1/roles"), []);
  const catalog = useLoad(
    () => api.get<Permission[]>("/api/v1/permissions"),
    [],
  );
  const action = useAction();
  const [code, setCode] = useState("");
  const [name, setName] = useState("");
  const [permissions, setPermissions] = useState<Set<string>>(
    new Set(["project.read"]),
  );

  async function create(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post("/api/v1/roles", {
        code: code.toUpperCase(),
        name,
        permissions: [...permissions],
      }),
    );
    if (ok) {
      setCode("");
      setName("");
      roles.reload();
    }
  }

  return (
    <>
      <PageTitle title="Roles and permissions" />
      <ErrorText>{roles.error ?? catalog.error}</ErrorText>
      <div className="grid gap-4 md:grid-cols-2">
        {(roles.data ?? []).map((r) => (
          <RoleCard
            key={r.code}
            role={r}
            catalog={catalog.data ?? []}
            onChanged={roles.reload}
          />
        ))}
      </div>
      <Card className="mt-4">
        <CardHeader>
          <CardTitle>New project role</CardTitle>
        </CardHeader>
        <CardContent>
          <form className="space-y-3" onSubmit={(e) => void create(e)}>
            <div className="flex flex-wrap gap-3">
              <Field label="Code" hint="UPPER_SNAKE_CASE, e.g. RELEASE_MANAGER">
                <Input
                  required
                  pattern="[A-Za-z][A-Za-z0-9_]{2,63}"
                  value={code}
                  onChange={(e) => setCode(e.target.value)}
                />
              </Field>
              <Field label="Name">
                <Input
                  required
                  maxLength={200}
                  value={name}
                  onChange={(e) => setName(e.target.value)}
                />
              </Field>
            </div>
            <PermissionPicker
              catalog={catalog.data ?? []}
              selected={permissions}
              onChange={setPermissions}
            />
            <ErrorText>{action.error}</ErrorText>
            <Button type="submit" disabled={action.busy}>
              Create role
            </Button>
          </form>
        </CardContent>
      </Card>
    </>
  );
}
