import { useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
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
import type { Page, Project } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";

export function ProjectsPage() {
  const { hasGlobal } = useAuth();
  const projectContext = useProject();
  const [includeArchived, setIncludeArchived] = useState(false);
  const projects = useLoad(
    () =>
      api.get<Page<Project>>(
        `/api/v1/projects?size=100&includeArchived=${includeArchived}`,
      ),
    [includeArchived],
  );
  const action = useAction();
  const [key, setKey] = useState("");
  const [name, setName] = useState("");

  async function create(event: FormEvent) {
    event.preventDefault();
    const ok = await action.run(() =>
      api.post("/api/v1/projects", { key, name }),
    );
    if (ok) {
      setKey("");
      setName("");
      projects.reload();
      projectContext.reload();
    }
  }

  return (
    <>
      <PageTitle title="Projects">
        <Checkbox
          label="Show archived"
          checked={includeArchived}
          onChange={(e) => setIncludeArchived(e.target.checked)}
        />
      </PageTitle>
      {hasGlobal("project.create") && (
        <Card className="mb-4">
          <CardHeader>
            <CardTitle>New project</CardTitle>
          </CardHeader>
          <CardContent>
            <form
              className="flex flex-wrap items-end gap-3"
              onSubmit={(e) => void create(e)}
            >
              <Field label="Key" hint="lower-case, digits and dashes">
                <Input
                  required
                  pattern="[a-z0-9][a-z0-9-]{1,62}"
                  value={key}
                  onChange={(e) => setKey(e.target.value)}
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
              <Button type="submit" disabled={action.busy}>
                Create project
              </Button>
            </form>
            <ErrorText>{action.error}</ErrorText>
          </CardContent>
        </Card>
      )}
      <ErrorText>{projects.error}</ErrorText>
      {projects.data && projects.data.items.length === 0 && (
        <p className="text-muted text-sm">
          You are not a member of any project yet.
        </p>
      )}
      <Table head={["Project", "Key", "Application", "Status"]}>
        {(projects.data?.items ?? []).map((p) => (
          <tr key={p.id}>
            <Td>
              <Link
                className="text-primary font-medium underline"
                to={`/projects/${p.id}`}
              >
                {p.name}
              </Link>
            </Td>
            <Td>{p.key}</Td>
            <Td>{p.applicationName ?? "—"}</Td>
            <Td>
              <Badge tone={p.status === "ACTIVE" ? "success" : "neutral"}>
                {p.status}
              </Badge>
            </Td>
          </tr>
        ))}
      </Table>
    </>
  );
}
