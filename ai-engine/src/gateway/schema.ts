import { createHash } from "node:crypto";
import {
  ContractValidator,
  readSchemaFile,
  type ValidationIssue,
} from "@qai/contracts";

/** Keywords some providers' structured-output modes reject; they are enforced locally instead. */
const STRIPPED = new Set([
  "maxItems",
  "minItems",
  "maxLength",
  "minLength",
  "minimum",
  "maximum",
  "exclusiveMinimum",
  "exclusiveMaximum",
  "multipleOf",
  "pattern",
  "title",
  "$schema",
  "$id",
]);

/** Deep copy of a JSON Schema without the size/format bounds providers may not support. */
export function toProviderSchema(schema: unknown): Record<string, unknown> {
  return strip(schema) as Record<string, unknown>;
}

function strip(node: unknown): unknown {
  if (Array.isArray(node)) return node.map(strip);
  if (node === null || typeof node !== "object") return node;
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(node)) {
    if (STRIPPED.has(k)) continue;
    out[k] = strip(v);
  }
  return out;
}

export type AgentOutputName =
  | "OrchestratorPlan"
  | "DiscoveryOutput"
  | "AnalysisOutput"
  | "TestDesignOutput"
  | "ScriptOutput"
  | "ValidationOutput"
  | "ChangeDetectionOutput"
  | "FailureAnalysisOutput"
  | "MaintenanceOutput"
  | "TestCaseDraftsOutput"
  | "ScriptBodiesOutput";

const validator = new ContractValidator();
const agentDefs = readSchemaFile<{
  $defs: Record<string, Record<string, unknown>>;
}>("agents.schema.json").$defs;

/** The full (locally validated) schema of an agent output. */
export function agentOutputSchema(
  name: AgentOutputName,
): Record<string, unknown> {
  const def = agentDefs[name];
  if (!def) throw new Error(`Unknown agent output schema ${name}`);
  return def;
}

/** Validates an agent output against its contract (including size bounds). */
export function validateAgentOutput<T>(
  name: AgentOutputName,
  value: unknown,
): { ok: true; value: T } | { ok: false; issues: ValidationIssue[] } {
  return validator.validate<T>("agents.schema.json", value, name);
}

/** Canonical JSON (sorted keys) so equal values always hash equally. */
export function canonicalJson(value: unknown): string {
  return JSON.stringify(sortKeys(value));
}

function sortKeys(v: unknown): unknown {
  if (Array.isArray(v)) return v.map(sortKeys);
  if (v === null || typeof v !== "object") return v;
  return Object.fromEntries(
    Object.keys(v)
      .sort()
      .map((k) => [k, sortKeys((v as Record<string, unknown>)[k])]),
  );
}

export function sha256(text: string): string {
  return createHash("sha256").update(text, "utf8").digest("hex");
}

export function contentHash(value: unknown): string {
  return sha256(canonicalJson(value));
}

/** Rough token estimate (no tokenizer dependency): ~4 characters per token, rounded up, plus overhead. */
export function estimateTokens(text: string): number {
  return Math.ceil(text.length / 4) + 16;
}
