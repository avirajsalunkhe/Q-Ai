import { useState } from "react";
import { PageTitle } from "@/components/AppLayout";
import { Button } from "@/components/ui/button";
import { Field, Input } from "@/components/ui/form";
import type { ProjectJob } from "@/lib/types";
import { useProject } from "@/project/ProjectContext";
import { SignInPrompts } from "./DiscoveryPanel";
import { JobList } from "./JobList";
import { LogView } from "./LogView";
import { ProjectGate, Section } from "./common";

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function LiveLogsPage() {
  return (
    <ProjectGate permission="project.read">
      {(project) => (
        <LiveLogs projectId={project.id} projectName={project.name} />
      )}
    </ProjectGate>
  );
}

function LiveLogs({
  projectId,
  projectName,
}: {
  projectId: string;
  projectName: string;
}) {
  const { can } = useProject();
  const [job, setJob] = useState<ProjectJob | null>(null);
  const [runInput, setRunInput] = useState("");
  const [runId, setRunId] = useState<string | undefined>();
  const runValid = runInput === "" || UUID.test(runInput.trim());

  return (
    <>
      <PageTitle
        title="Live logs"
        description={`Real-time, ordered event stream for ${projectName}${job ? ` · job ${job.job.id.slice(0, 8)}` : ""}${runId ? ` · run ${runId.slice(0, 8)}` : ""}`}
      >
        {(job || runId) && (
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              setJob(null);
              setRunId(undefined);
              setRunInput("");
            }}
          >
            Show all events
          </Button>
        )}
      </PageTitle>
      <SignInPrompts projectId={projectId} canRun={can("exploration.run")} />
      <div className="grid gap-4 xl:grid-cols-[1fr_22rem]">
        <LogView
          key={`${job?.job.id ?? ""}:${runId ?? ""}`}
          projectId={projectId}
          jobId={job?.job.id}
          runId={runId}
        />
        <div className="space-y-4">
          <Section title="Filter by job">
            <JobList
              projectId={projectId}
              selectedId={job?.job.id}
              onSelect={(j) => setJob(j)}
              emptyText="Jobs appear when exploration, generation or execution is requested."
            />
          </Section>
          <Section title="Filter by execution run">
            <form
              className="flex items-end gap-2"
              onSubmit={(e) => {
                e.preventDefault();
                if (runValid) setRunId(runInput.trim() || undefined);
              }}
            >
              <Field label="Run ID">
                <Input
                  value={runInput}
                  onChange={(e) => setRunInput(e.target.value)}
                  placeholder="UUID"
                  aria-invalid={!runValid}
                />
              </Field>
              <Button type="submit" size="sm" disabled={!runValid}>
                Apply
              </Button>
            </form>
          </Section>
        </div>
      </div>
    </>
  );
}
