import { AGENTS } from "../agents/definitions.js";
import type { PlanNode } from "./dag.js";

export type TaskState =
  "QUEUED" | "RUNNING" | "SUCCEEDED" | "FAILED" | "CANCELLED" | "SKIPPED";

export interface TaskOutcome {
  state: "SUCCEEDED" | "FAILED" | "CANCELLED";
  output?: unknown;
  error?: { code: string; message: string };
  /** Stop scheduling and cancel running tasks (budget exhausted, a fail-job agent failed). */
  stopJob?: string;
}

export interface UpstreamOutput {
  agent: string;
  output: unknown;
}

export interface GraphOptions {
  nodes: PlanNode[];
  /** Outputs of tasks that already succeeded (recovery after a restart); they are not run again. */
  completed: ReadonlyMap<string, unknown>;
  concurrency: number;
  signal: AbortSignal;
  run(
    node: PlanNode,
    upstream: Record<string, UpstreamOutput>,
    signal: AbortSignal,
  ): Promise<TaskOutcome>;
  onSkip(node: PlanNode, reason: string): Promise<void>;
  onCancel(node: PlanNode, reason: string): Promise<void>;
}

export interface GraphResult {
  states: Map<string, TaskState>;
  outputs: Map<string, unknown>;
  errors: Map<string, { code: string; message: string }>;
  stoppedBy?: string;
}

const TERMINAL: ReadonlySet<TaskState> = new Set([
  "SUCCEEDED",
  "FAILED",
  "CANCELLED",
  "SKIPPED",
]);

/**
 * Runs a task graph: independent tasks run concurrently (at most `concurrency` at once), a task starts only when
 * all its dependencies are terminal and receives only the validated outputs of the upstream agents it declares.
 * A failed required dependency skips the task. Cancellation (outer signal or stopJob) aborts running tasks and
 * cancels everything not started. There is no other way for agents to talk to each other.
 */
export async function runGraph(opts: GraphOptions): Promise<GraphResult> {
  const states = new Map<string, TaskState>();
  const outputs = new Map<string, unknown>();
  const errors = new Map<string, { code: string; message: string }>();
  const byKey = new Map(opts.nodes.map((n) => [n.key, n]));
  for (const n of opts.nodes) {
    if (opts.completed.has(n.key)) {
      states.set(n.key, "SUCCEEDED");
      outputs.set(n.key, opts.completed.get(n.key));
    } else {
      states.set(n.key, "QUEUED");
    }
  }
  const local = new AbortController();
  const onOuterAbort = (): void => local.abort(opts.signal.reason);
  if (opts.signal.aborted) local.abort(opts.signal.reason);
  else opts.signal.addEventListener("abort", onOuterAbort, { once: true });

  let stoppedBy: string | undefined;
  const running = new Map<string, Promise<void>>();
  const concurrency = Math.max(1, opts.concurrency);

  const start = (node: PlanNode): void => {
    states.set(node.key, "RUNNING");
    const def = AGENTS[node.agent];
    const upstream: Record<string, UpstreamOutput> = {};
    for (const d of node.dependsOn) {
      const dep = byKey.get(d);
      if (
        dep &&
        states.get(d) === "SUCCEEDED" &&
        def.upstream.includes(dep.agent)
      )
        upstream[d] = { agent: dep.agent, output: outputs.get(d) };
    }
    const work = opts
      .run(node, upstream, local.signal)
      .catch((err: unknown): TaskOutcome => ({
        state: local.signal.aborted ? "CANCELLED" : "FAILED",
        error: {
          code: "INTERNAL",
          message: err instanceof Error ? err.name : "task failed",
        },
      }))
      .then((outcome) => {
        states.set(node.key, outcome.state);
        if (outcome.state === "SUCCEEDED")
          outputs.set(node.key, outcome.output);
        if (outcome.error) errors.set(node.key, outcome.error);
        if (outcome.stopJob && !stoppedBy) {
          stoppedBy = outcome.stopJob;
          local.abort("stop");
        }
      })
      .finally(() => running.delete(node.key));
    running.set(node.key, work);
  };

  try {
    for (;;) {
      if (local.signal.aborted && !stoppedBy) stoppedBy = "cancelled";
      if (!stoppedBy) {
        for (const node of opts.nodes) {
          if (states.get(node.key) !== "QUEUED") continue;
          const deps = node.dependsOn.map((d) => states.get(d));
          if (!deps.every((s) => s !== undefined && TERMINAL.has(s))) continue;
          const blocker = node.dependsOn.find((d) => {
            const s = states.get(d);
            const dep = byKey.get(d);
            if (s === "SUCCEEDED" || !dep) return false;
            const def = AGENTS[node.agent];
            return (
              def.upstream.includes(dep.agent) &&
              !def.optionalUpstream.includes(dep.agent)
            );
          });
          if (blocker) {
            states.set(node.key, "SKIPPED");
            await opts.onSkip(
              node,
              `required input from "${blocker}" is unavailable`,
            );
            continue;
          }
          if (running.size >= concurrency) break;
          start(node);
        }
      }
      if (running.size === 0) {
        const pending = opts.nodes.filter(
          (n) => states.get(n.key) === "QUEUED",
        );
        if (pending.length === 0) break;
        // Nothing is running and nothing became ready: only possible after a stop.
        for (const n of pending) {
          states.set(n.key, "CANCELLED");
          await opts.onCancel(n, stoppedBy ?? "cancelled");
        }
        break;
      }
      await Promise.race(running.values());
    }
  } finally {
    opts.signal.removeEventListener("abort", onOuterAbort);
  }
  return { states, outputs, errors, ...(stoppedBy ? { stoppedBy } : {}) };
}
