import { useState, type FormEvent } from "react";
import { Button } from "@/components/ui/button";
import {
  ErrorText,
  Field,
  Input,
  Select,
  Textarea,
} from "@/components/ui/form";
import { humanize } from "@/lib/format";
import { api } from "@/lib/session";
import {
  CONFIDENCES,
  EMPTY_FORM,
  FEASIBILITIES,
  MUTATION_RISKS,
  PRIORITIES,
  SCENARIO_TYPES,
  SEVERITIES,
  fromForm,
  toForm,
  type CaseForm,
  type TestCaseDetail,
} from "@/lib/testcases";
import { TEST_CATEGORIES, type ModuleNode } from "@/lib/types";
import { useAction } from "@/lib/useLoad";

/**
 * Create a test case, or edit one (a new version with the same id; the server rejects the save when someone
 * else saved first). Editing a validated or automated case returns it to DRAFT for review.
 */
export function TestCaseEditor({
  projectId,
  modules,
  existing,
  defaultModuleId,
  onSaved,
  onCancel,
}: {
  projectId: string;
  modules: ModuleNode[];
  existing?: TestCaseDetail;
  defaultModuleId?: string;
  onSaved: (saved: TestCaseDetail) => void;
  onCancel: () => void;
}) {
  const [form, setForm] = useState<CaseForm>(
    existing ? toForm(existing.content) : EMPTY_FORM,
  );
  const [moduleId, setModuleId] = useState(
    existing?.moduleId ?? defaultModuleId ?? "",
  );
  const [changeNote, setChangeNote] = useState("");
  const save = useAction();
  const set =
    <K extends keyof CaseForm>(key: K) =>
    (value: CaseForm[K]) =>
      setForm((f) => ({ ...f, [key]: value }));

  async function submit(e: FormEvent) {
    e.preventDefault();
    const body = {
      ...(moduleId ? { moduleId } : {}),
      content: fromForm(form, existing?.content),
      ...(existing ? { baseVersion: existing.currentVersion } : {}),
      ...(changeNote.trim() ? { changeNote: changeNote.trim() } : {}),
    };
    let saved: TestCaseDetail | undefined;
    const ok = await save.run(async () => {
      saved = existing
        ? await api.put<TestCaseDetail>(
            `/api/v1/projects/${projectId}/test-cases/${existing.id}`,
            body,
          )
        : await api.post<TestCaseDetail>(
            `/api/v1/projects/${projectId}/test-cases`,
            body,
          );
    });
    if (ok && saved) onSaved(saved);
  }

  const options = <T extends string>(values: readonly T[]) =>
    values.map((v) => (
      <option key={v} value={v}>
        {humanize(v)}
      </option>
    ));

  return (
    <form onSubmit={submit} className="space-y-3">
      {existing &&
        ["VALIDATED", "READY_FOR_AUTOMATION", "AUTOMATED"].includes(
          existing.status,
        ) && (
          <p className="rounded-md bg-warning/10 p-2 text-sm">
            Saving changes returns this{" "}
            {humanize(existing.status).toLowerCase()} case to Draft for review.
          </p>
        )}
      <Field label="Title">
        <Input
          required
          maxLength={300}
          value={form.title}
          onChange={(e) => set("title")(e.target.value)}
        />
      </Field>
      <Field label="Module">
        <Select value={moduleId} onChange={(e) => setModuleId(e.target.value)}>
          <option value="">No module</option>
          {modules.map((m) => (
            <option key={m.id} value={m.id}>
              {m.name}
            </option>
          ))}
        </Select>
      </Field>
      <div className="grid grid-cols-2 gap-3 md:grid-cols-4">
        <Field label="Category">
          <Select
            value={form.category}
            onChange={(e) =>
              set("category")(e.target.value as CaseForm["category"])
            }
          >
            {options(TEST_CATEGORIES)}
          </Select>
        </Field>
        <Field label="Scenario">
          <Select
            value={form.subcategory}
            onChange={(e) =>
              set("subcategory")(e.target.value as CaseForm["subcategory"])
            }
          >
            {options(SCENARIO_TYPES)}
          </Select>
        </Field>
        <Field label="Priority">
          <Select
            value={form.priority}
            onChange={(e) =>
              set("priority")(e.target.value as CaseForm["priority"])
            }
          >
            {PRIORITIES.map((p) => (
              <option key={p}>{p}</option>
            ))}
          </Select>
        </Field>
        <Field label="Severity">
          <Select
            value={form.severity}
            onChange={(e) =>
              set("severity")(e.target.value as CaseForm["severity"])
            }
          >
            {options(SEVERITIES)}
          </Select>
        </Field>
        <Field label="Mutation risk">
          <Select
            value={form.mutationRisk}
            onChange={(e) =>
              set("mutationRisk")(e.target.value as CaseForm["mutationRisk"])
            }
          >
            {options(MUTATION_RISKS)}
          </Select>
        </Field>
        <Field label="Automation">
          <Select
            value={form.automationFeasibility}
            onChange={(e) =>
              set("automationFeasibility")(
                e.target.value as CaseForm["automationFeasibility"],
              )
            }
          >
            {options(FEASIBILITIES)}
          </Select>
        </Field>
        <Field label="Confidence">
          <Select
            value={form.confidence}
            onChange={(e) =>
              set("confidence")(e.target.value as CaseForm["confidence"])
            }
          >
            {options(CONFIDENCES)}
          </Select>
        </Field>
        <Field label="Required role">
          <Input
            maxLength={100}
            value={form.requiredRole}
            onChange={(e) => set("requiredRole")(e.target.value)}
          />
        </Field>
      </div>
      <Field label="Description">
        <Textarea
          maxLength={4000}
          value={form.description}
          onChange={(e) => set("description")(e.target.value)}
        />
      </Field>
      <Field label="Preconditions" hint="One per line.">
        <Textarea
          value={form.preconditions}
          onChange={(e) => set("preconditions")(e.target.value)}
        />
      </Field>
      <Field
        label="Steps"
        hint="One per line: action => [OBSERVED|DOCUMENTED|INFERRED|UNKNOWN] expected result. The expected part is optional."
      >
        <Textarea
          required
          rows={5}
          className="font-mono text-xs"
          value={form.steps}
          onChange={(e) => set("steps")(e.target.value)}
        />
      </Field>
      <Field
        label="Expected results"
        hint="One per line, e.g. [OBSERVED] The dashboard opens. Only OBSERVED and DOCUMENTED results become assertions; INFERRED and UNKNOWN stay assumptions."
      >
        <Textarea
          rows={3}
          className="font-mono text-xs"
          value={form.expectedResults}
          onChange={(e) => set("expectedResults")(e.target.value)}
        />
      </Field>
      <div className="grid gap-3 md:grid-cols-2">
        <Field label="Tags" hint="Separated by ; or ,">
          <Input
            value={form.tags}
            onChange={(e) => set("tags")(e.target.value)}
          />
        </Field>
        <Field label="Environment restrictions" hint="e.g. non-production">
          <Input
            value={form.environmentRestrictions}
            onChange={(e) => set("environmentRestrictions")(e.target.value)}
          />
        </Field>
      </div>
      <Field label="Assumptions" hint="One per line.">
        <Textarea
          value={form.assumptions}
          onChange={(e) => set("assumptions")(e.target.value)}
        />
      </Field>
      {existing && (
        <Field label="Change note">
          <Input
            maxLength={500}
            value={changeNote}
            onChange={(e) => setChangeNote(e.target.value)}
          />
        </Field>
      )}
      <ErrorText>{save.error}</ErrorText>
      <div className="flex justify-end gap-2">
        <Button type="button" variant="outline" onClick={onCancel}>
          Cancel
        </Button>
        <Button type="submit" disabled={save.busy}>
          {existing ? "Save new version" : "Create test case"}
        </Button>
      </div>
    </form>
  );
}
