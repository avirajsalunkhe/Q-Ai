import { useState } from "react";
import { Pause, Play, Square } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useConfirm } from "@/components/ui/dialog";
import { useToast } from "@/components/ui/toast";
import { humanize } from "@/lib/format";
import { api, errorMessage } from "@/lib/session";
import type { Job, ProjectJob } from "@/lib/types";


/** Which lifecycle operations the backend accepts for a job in its current state (mirrors JobService). */
export function allowedActions(
  job: Pick<Job, "state" | "cancelRequested" | "pauseRequested">,
) {
  const running = job.state === "RUNNING";
  return {
    pause: job.state === "QUEUED" || (running && !job.pauseRequested && !job.cancelRequested),
    resume: job.state === "PAUSED" || (running && job.pauseRequested && !job.cancelRequested),
    cancel: job.state === "QUEUED" || job.state === "PAUSED" || (running && !job.cancelRequested),
  };
}
/**
 * Pause / Resume / Cancel wired to /api/v1/projects/{p}/jobs/{id}/… Buttons appear only for transitions the
 * job's state allows and when the user holds the run permission (the server re-checks both).
 */
export function JobControls({
  projectId,
  job,
  canRun,
  onChanged,
}: {
  projectId: string;
  job: Job;
  canRun: boolean;
  onChanged: (job: ProjectJob) => void;
}) {
  const confirm = useConfirm();
  const notify = useToast();
  const [busy, setBusy] = useState(false);
  if (!canRun) return null;
  const allowed = allowedActions(job);

  async function act(op: "pause" | "resume" | "cancel") {
    if (op === "cancel") {
      const ok = await confirm({
        title: "Cancel this job?",
        message: `${humanize(job.type.replace(/\./g, "_"))} job ${job.id.slice(0, 8)} will stop and cannot be resumed.`,
        confirmLabel: "Cancel job",
        destructive: true,
      });
      if (!ok) return;
    }
    setBusy(true);
    try {
      const result = await api.post<ProjectJob>(`/api/v1/projects/${projectId}/jobs/${job.id}/${op}`);
      notify(
        "success",
        op === "cancel" ? "Cancellation requested" : op === "pause" ? "Pause requested" : "Job resumed",
      );
      onChanged(result);
    } catch (e) {
      notify("error", errorMessage(e));
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="flex flex-wrap gap-2">
      {allowed.pause && (
        <Button
          variant="outline"
          size="sm"
          disabled={busy}
          onClick={() => void act("pause")}
        >
          <Pause className="size-4" aria-hidden /> Pause
        </Button>
      )}
      {allowed.resume && (
        <Button
          variant="outline"
          size="sm"
          disabled={busy}
          onClick={() => void act("resume")}
        >
          <Play className="size-4" aria-hidden /> Resume
        </Button>
      )}
      {allowed.cancel && (
        <Button
          variant="danger"
          size="sm"
          disabled={busy}
          onClick={() => void act("cancel")}
        >
          <Square className="size-4" aria-hidden /> Cancel
        </Button>
      )}
    </div>
  );
}
