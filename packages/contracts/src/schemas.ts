import { readdirSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";

export const CONTRACT_VERSION = "v1";
export const SCHEMA_ID_PREFIX = "https://contracts.q-ai.internal/v1/";

/** Absolute path of the bundled schemas/v1 directory (works from src/ under vitest and from dist/ at runtime). */
export const SCHEMA_DIR = path.resolve(
  path.dirname(fileURLToPath(import.meta.url)),
  "../schemas/v1",
);

export function readSchemaFile<T = unknown>(fileName: string): T {
  if (!/^[a-z0-9-]+(\.schema)?\.json$/.test(fileName)) {
    throw new Error(`Invalid contract file name: ${fileName}`);
  }
  return JSON.parse(readFileSync(path.join(SCHEMA_DIR, fileName), "utf8")) as T;
}

/** All JSON Schema documents (files ending in .schema.json), keyed by file name. */
export function loadAllSchemas(): Record<string, Record<string, unknown>> {
  const result: Record<string, Record<string, unknown>> = {};
  for (const file of readdirSync(SCHEMA_DIR)
    .filter((f) => f.endsWith(".schema.json"))
    .sort()) {
    result[file] = readSchemaFile<Record<string, unknown>>(file);
  }
  return result;
}

/** Builds the $id-based reference for a schema file, optionally pointing at one of its $defs. */
export function schemaRef(file: string, def?: string): string {
  return def
    ? `${SCHEMA_ID_PREFIX}${file}#/$defs/${def}`
    : `${SCHEMA_ID_PREFIX}${file}`;
}
