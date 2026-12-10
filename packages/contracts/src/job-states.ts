import type { JobState } from "./generated/contracts.js";
import { readSchemaFile } from "./schemas.js";

interface JobStatesDocument {
  states: JobState[];
  initial: JobState;
  terminal: JobState[];
  transitions: Record<JobState, JobState[]>;
}

const doc = readSchemaFile<JobStatesDocument>("job-states.json");

export const JOB_STATES: readonly JobState[] = Object.freeze([...doc.states]);
export const INITIAL_JOB_STATE: JobState = doc.initial;
export const TERMINAL_JOB_STATES: ReadonlySet<JobState> = new Set(doc.terminal);

export function isTerminal(state: JobState): boolean {
  return TERMINAL_JOB_STATES.has(state);
}

export function allowedTransitions(from: JobState): readonly JobState[] {
  return doc.transitions[from] ?? [];
}

export function canTransition(from: JobState, to: JobState): boolean {
  return allowedTransitions(from).includes(to);
}

export class InvalidJobTransitionError extends Error {
  constructor(
    readonly from: JobState,
    readonly to: JobState,
  ) {
    super(`Invalid job state transition ${from} -> ${to}`);
    this.name = "InvalidJobTransitionError";
  }
}

export function assertTransition(from: JobState, to: JobState): void {
  if (!canTransition(from, to)) throw new InvalidJobTransitionError(from, to);
}
