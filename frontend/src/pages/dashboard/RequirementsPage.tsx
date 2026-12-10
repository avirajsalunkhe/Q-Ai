import { useState, type FormEvent } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { DataTable, Pagination } from "@/components/ui/data-table";
import {
  ErrorText,
  Field,
  Input,
  Notice,
  Select,
  Textarea,
} from "@/components/ui/form";
import { humanize, relativeTime } from "@/lib/format";
import { api } from "@/lib/session";
import {
  REQUIREMENT_SOURCE_KINDS,
  type Requirement,
  type RequirementSource,
  type RequirementUploadResult,
} from "@/lib/testcases";
import type { Page } from "@/lib/types";
import { useAction, useLoad } from "@/lib/useLoad";
import { useProject } from "@/project/ProjectContext";
import { ProjectGate, Section, query } from "./common";
import { TestCaseTabs } from "./TestCasesPage";

export function RequirementsPage() {
  return (
    <ProjectGate permission="generation.read">
      {(p) => <Requirements projectId={p.id} />}
    </ProjectGate>
  );
}

const STATUS_TONE = {
  PROPOSED: "warning",
  APPROVED: "success",
  REJECTED: "danger",
  RETIRED: "neutral",
} as const;
const MAX_CHARS = 1_000_000;

function Requirements({ projectId }: { projectId: string }) {
  const { permissions } = useProject();
  const base = `/api/v1/projects/${projectId}`;
  const [kind, setKind] = useState("");
  const [status, setStatus] = useState("");
  const [q, setQ] = useState("");
  const [page, setPage] = useState(0);
  const list = useLoad(
    () =>
      api.get<Page<Requirement>>(
        `${base}/requirements${query({ kind, status, q, page, size: 25 })}`,
      ),
    [base, kind, status, q, page],
  );
  const sources = useLoad(
    () => api.get<RequirementSource[]>(`${base}/requirements/sources`),
    [base],
  );
  const decide = useAction();
  const reload = () => {
    list.reload();
    sources.reload();
  };
  const canRun = permissions.has("generation.run");
  const canApproveRules = permissions.has("project.update");
  return (
    <>
      <PageTitle
        title="Requirements"
        description="User stories, acceptance criteria, requirements, business rules and API specifications used for generation. Uploaded documents are untrusted data."
      />
      <TestCaseTabs />
      <div className="grid gap-4 xl:grid-cols-3">
        {canRun && <Upload base={base} onUploaded={reload} />}
        <Section title="Sources" className="xl:col-span-2">
          <DataTable
            caption="Requirement sources"
            rows={sources.data ?? null}
            loading={sources.loading}
            error={sources.error}
            rowKey={(s) => s.id}
            empty={{ title: "No documents uploaded" }}
            columns={[
              { key: "name", header: "Name", render: (s) => s.name },
              { key: "kind", header: "Kind", render: (s) => humanize(s.kind) },
              {
                key: "items",
                header: "Items",
                render: (s) => s.itemCount,
                className: "text-right",
              },
              {
                key: "at",
                header: "Uploaded",
                render: (s) => relativeTime(s.createdAt),
              },
            ]}
          />
        </Section>
      </div>
      <Section title="Requirements" className="mt-4">
        <div className="mb-3 flex flex-wrap gap-2">
          <Input
            type="search"
            aria-label="Search requirements"
            placeholder="Search title or key…"
            value={q}
            onChange={(e) => {
              setPage(0);
              setQ(e.target.value);
            }}
            className="w-56"
          />
          <Select
            aria-label="Kind"
            value={kind}
            onChange={(e) => {
              setPage(0);
              setKind(e.target.value);
            }}
            className="w-auto"
          >
            <option value="">All kinds</option>
            {[
              "USER_STORY",
              "ACCEPTANCE_CRITERION",
              "REQUIREMENT",
              "BUSINESS_RULE",
              "API_OPERATION",
            ].map((k) => (
              <option key={k} value={k}>
                {humanize(k)}
              </option>
            ))}
          </Select>
          <Select
            aria-label="Status"
            value={status}
            onChange={(e) => {
              setPage(0);
              setStatus(e.target.value);
            }}
            className="w-auto"
          >
            <option value="">All statuses</option>
            {Object.keys(STATUS_TONE).map((s) => (
              <option key={s} value={s}>
                {humanize(s)}
              </option>
            ))}
          </Select>
        </div>
        <ErrorText>{decide.error}</ErrorText>
        <DataTable
          caption="Requirements"
          rows={list.data?.items ?? null}
          loading={list.loading}
          error={list.error}
          rowKey={(r) => r.id}
          empty={{
            title: "No requirements",
            description:
              "Upload or paste user stories, acceptance criteria, rules or an OpenAPI document.",
          }}
          columns={[
            {
              key: "key",
              header: "Key",
              render: (r) => <span className="font-mono text-xs">{r.key}</span>,
            },
            {
              key: "title",
              header: "Requirement",
              render: (r) => (
                <div>
                  <div>{r.title}</div>
                  {r.body && r.body !== r.title && (
                    <div className="line-clamp-2 whitespace-pre-wrap text-xs text-muted">
                      {r.body}
                    </div>
                  )}
                </div>
              ),
            },
            { key: "kind", header: "Kind", render: (r) => humanize(r.kind) },
            {
              key: "status",
              header: "Status",
              render: (r) => (
                <Badge tone={STATUS_TONE[r.status]}>{humanize(r.status)}</Badge>
              ),
            },
            {
              key: "cases",
              header: "Cases",
              render: (r) => r.testCaseCount,
              className: "text-right",
            },
            {
              key: "actions",
              header: "",
              render: (r) =>
                canRun && (
                  <div
                    className="flex gap-1"
                    onClick={(e) => e.stopPropagation()}
                  >
                    {r.status !== "APPROVED" &&
                      (r.kind !== "BUSINESS_RULE" || canApproveRules) && (
                        <Button
                          size="sm"
                          variant="outline"
                          disabled={decide.busy}
                          onClick={async () =>
                            (await decide.run(() =>
                              api.patch(`${base}/requirements/${r.id}`, {
                                status: "APPROVED",
                              }),
                            )) && list.reload()
                          }
                        >
                          Approve
                        </Button>
                      )}
                    {r.status === "PROPOSED" && (
                      <Button
                        size="sm"
                        variant="ghost"
                        disabled={decide.busy}
                        onClick={async () =>
                          (await decide.run(() =>
                            api.patch(`${base}/requirements/${r.id}`, {
                              status: "REJECTED",
                            }),
                          )) && list.reload()
                        }
                      >
                        Reject
                      </Button>
                    )}
                    {r.status === "APPROVED" && (
                      <Button
                        size="sm"
                        variant="ghost"
                        disabled={decide.busy}
                        onClick={async () =>
                          (await decide.run(() =>
                            api.patch(`${base}/requirements/${r.id}`, {
                              status: "RETIRED",
                            }),
                          )) && list.reload()
                        }
                      >
                        Retire
                      </Button>
                    )}
                  </div>
                ),
            },
          ]}
          footer={
            list.data && (
              <Pagination
                page={list.data.page}
                size={list.data.size}
                total={list.data.total}
                onPage={setPage}
              />
            )
          }
        />
        <p className="mt-2 text-xs text-muted">
          Business rules are used for generation only after a project
          administrator approves them.
        </p>
      </Section>
    </>
  );
}

function Upload({
  base,
  onUploaded,
}: {
  base: string;
  onUploaded: () => void;
}) {
  const [kind, setKind] = useState<string>("USER_STORIES");
  const [name, setName] = useState("");
  const [content, setContent] = useState("");
  const [result, setResult] = useState<RequirementUploadResult | null>(null);
  const run = useAction();

  async function readFile(file: File) {
    if (file.size > MAX_CHARS * 4) {
      run.setError("The file is too large (at most 1,000,000 characters)");
      return;
    }
    setName(file.name);
    setContent(await file.text());
    if (/\.(ya?ml|json)$/i.test(file.name)) setKind("OPENAPI");
    else if (/\.csv$/i.test(file.name)) setKind("CSV");
  }

  async function submit(e: FormEvent) {
    e.preventDefault();
    let res: RequirementUploadResult | null = null;
    const ok = await run.run(async () => {
      res = await api.post<RequirementUploadResult>(
        `${base}/requirements/sources`,
        { kind, name: name.trim() || "Pasted text", content },
      );
    });
    if (ok && res) {
      setResult(res);
      setContent("");
      setName("");
      onUploaded();
    }
  }
  return (
    <Section title="Add requirements">
      <form onSubmit={submit} className="space-y-3 text-sm">
        <Field label="Kind">
          <Select value={kind} onChange={(e) => setKind(e.target.value)}>
            {REQUIREMENT_SOURCE_KINDS.map((k) => (
              <option key={k} value={k}>
                {k === "OPENAPI" ? "OpenAPI (JSON or YAML)" : humanize(k)}
              </option>
            ))}
          </Select>
        </Field>
        <Field
          label="File"
          hint="Markdown or text, CSV (title column required), or OpenAPI JSON/YAML. PDF and Word are not supported yet."
        >
          <input
            type="file"
            className="mt-1 block text-sm"
            accept=".md,.txt,.csv,.json,.yaml,.yml"
            onChange={(e) =>
              e.target.files?.[0] && void readFile(e.target.files[0])
            }
          />
        </Field>
        <Field label="Name">
          <Input
            maxLength={200}
            value={name}
            onChange={(e) => setName(e.target.value)}
            placeholder="checkout-stories.md"
          />
        </Field>
        <Field
          label="Content"
          hint="Or paste it here. 'As a … I want …' lines become stories; Given/When/Then blocks become acceptance criteria."
        >
          <Textarea
            rows={8}
            className="font-mono text-xs"
            maxLength={MAX_CHARS}
            value={content}
            onChange={(e) => setContent(e.target.value)}
          />
        </Field>
        <ErrorText>{run.error}</ErrorText>
        <Notice>
          {result &&
            `${result.created} new, ${result.existing} already known.${result.warnings.length ? ` ${result.warnings.slice(0, 3).join(" ")}` : ""}`}
        </Notice>
        <Button type="submit" disabled={run.busy || !content.trim()}>
          Upload
        </Button>
      </form>
    </Section>
  );
}
