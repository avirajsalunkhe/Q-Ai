import type { AgentType } from "@qai/contracts";

/** One node of a job's task graph. */
export interface PlanNode {
  key: string;
  agent: AgentType;
  objective: string;
  dependsOn: string[];
}

export const MAX_TASKS = 24;
const KEY = /^[a-z0-9][a-z0-9._-]{0,63}$/;

/**
 * Structural validation of a task graph: unique well-formed keys, only allowed agents (never the orchestrator, so
 * planning cannot recurse), known dependencies, bounded size and no cycles.
 */
export function validateGraph(
  nodes: PlanNode[],
  allowedAgents: ReadonlySet<AgentType>,
  maxTasks = MAX_TASKS,
): string[] {
  const errors: string[] = [];
  if (nodes.length === 0) errors.push("the plan has no tasks");
  if (nodes.length > maxTasks)
    errors.push(`the plan has more than ${maxTasks} tasks`);
  const keys = new Set<string>();
  for (const n of nodes) {
    if (!KEY.test(n.key))
      errors.push(`invalid task key "${n.key.slice(0, 64)}"`);
    if (keys.has(n.key)) errors.push(`duplicate task key "${n.key}"`);
    keys.add(n.key);
    if (n.agent === "orchestrator")
      errors.push("the orchestrator cannot be planned as a task");
    else if (!allowedAgents.has(n.agent))
      errors.push(`agent ${n.agent} is not allowed for this job`);
  }
  for (const n of nodes) {
    for (const d of n.dependsOn) {
      if (d === n.key) errors.push(`task "${n.key}" depends on itself`);
      else if (!keys.has(d))
        errors.push(`task "${n.key}" depends on unknown task "${d}"`);
    }
  }
  if (errors.length === 0 && topologicalOrder(nodes) === null)
    errors.push("the plan contains a cycle");
  return errors;
}

/** Kahn's algorithm; null when the graph has a cycle. Ties keep plan order (deterministic). */
export function topologicalOrder(nodes: PlanNode[]): PlanNode[] | null {
  const indegree = new Map(nodes.map((n) => [n.key, n.dependsOn.length]));
  const dependents = new Map<string, string[]>();
  for (const n of nodes)
    for (const d of n.dependsOn)
      dependents.set(d, [...(dependents.get(d) ?? []), n.key]);
  const byKey = new Map(nodes.map((n) => [n.key, n]));
  const queue = nodes.filter((n) => n.dependsOn.length === 0).map((n) => n.key);
  const out: PlanNode[] = [];
  while (queue.length) {
    const key = queue.shift() as string;
    const node = byKey.get(key);
    if (node) out.push(node);
    for (const next of dependents.get(key) ?? []) {
      const left = (indegree.get(next) ?? 0) - 1;
      indegree.set(next, left);
      if (left === 0) queue.push(next);
    }
  }
  return out.length === nodes.length ? out : null;
}
