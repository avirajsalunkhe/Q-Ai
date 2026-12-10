import Ajv2020 from "ajv/dist/2020.js";
import type { ErrorObject, ValidateFunction } from "ajv";
import addFormats from "ajv-formats";
import { loadAllSchemas, schemaRef } from "./schemas.js";

export interface ValidationIssue {
  path: string;
  message: string;
}

export type ValidationResult<T> =
  { ok: true; value: T } | { ok: false; issues: ValidationIssue[] };

export class ContractValidationError extends Error {
  constructor(
    readonly ref: string,
    readonly issues: ValidationIssue[],
  ) {
    super(
      `Contract violation for ${ref}: ${issues.map((i) => `${i.path || "/"} ${i.message}`).join("; ")}`,
    );
    this.name = "ContractValidationError";
  }
}

/**
 * Validates data against the v1 JSON Schemas. Create once and reuse: compiling schemas is expensive.
 * References are schema file names ("job-envelope.schema.json") or (file, $def) pairs.
 */
export class ContractValidator {
  private readonly ajv: Ajv2020;
  private readonly cache = new Map<string, ValidateFunction>();

  constructor() {
    this.ajv = new Ajv2020({
      allErrors: true,
      strict: true,
      strictRequired: false,
      allowUnionTypes: true,
    });
    addFormats(this.ajv);
    for (const schema of Object.values(loadAllSchemas())) {
      this.ajv.addSchema(schema);
    }
  }

  validate<T>(file: string, data: unknown, def?: string): ValidationResult<T> {
    const ref = schemaRef(file, def);
    const fn = this.compiled(ref);
    if (fn(data)) return { ok: true, value: data as T };
    return { ok: false, issues: (fn.errors ?? []).map(toIssue) };
  }

  assert<T>(file: string, data: unknown, def?: string): T {
    const result = this.validate<T>(file, data, def);
    if (!result.ok)
      throw new ContractValidationError(schemaRef(file, def), result.issues);
    return result.value;
  }

  private compiled(ref: string): ValidateFunction {
    let fn = this.cache.get(ref);
    if (!fn) {
      fn = this.ajv.getSchema(ref);
      if (!fn) throw new Error(`Unknown contract schema: ${ref}`);
      this.cache.set(ref, fn);
    }
    return fn;
  }
}

function toIssue(e: ErrorObject): ValidationIssue {
  return { path: e.instancePath, message: e.message ?? e.keyword };
}
