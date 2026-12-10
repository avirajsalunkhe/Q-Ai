import { describe, expect, it } from "vitest";
import {
  ContractValidationError,
  ContractValidator,
  JOB_STATES,
  QUEUES,
  TERMINAL_JOB_STATES,
  assertTransition,
  canTransition,
  loadAllSchemas,
  queueStream,
  readSchemaFile,
  type JobEnvelope,
} from "../src/index.js";

const validator = new ContractValidator();
const uuid = "01936b1e-7a3c-7cc2-9b1e-0123456789ab";
const now = "2026-12-10T10:15:30.123Z";

describe("schema catalogue", () => {
  const schemas = loadAllSchemas();

  it("contains every Phase 1 contract", () => {
    const titles = Object.values(schemas).map((s) => s["title"]);
    for (const t of [
      "Project",
      "Environment",
      "ApplicationModule",
      "ExplorationJob",
      "AgentTask",
      "Evidence",
      "TestCase",
      "TestScript",
      "GenerationJob",
      "ExecutionRun",
      "ExecutionResult",
      "Artifact",
      "ApplicationEvent",
      "AuditEvent",
      "ChangeSet",
      "Job",
      "JobEnvelope",
      "ApiError",
    ]) {
      expect(titles).toContain(t);
    }
  });

  it("gives every schema a v1 $id matching its file name", () => {
    for (const [file, schema] of Object.entries(schemas)) {
      expect(schema["$id"]).toBe(`https://contracts.q-ai.internal/v1/${file}`);
    }
  });
});

describe("ContractValidator", () => {
  const envelope: JobEnvelope = {
    schemaVersion: 1,
    messageId: uuid,
    jobId: uuid,
    type: "system.echo",
    queue: "automation",
    correlationId: "corr-12345678",
    dispatchedAt: now,
  };

  it("accepts a valid job envelope", () => {
    expect(validator.validate("job-envelope.schema.json", envelope).ok).toBe(
      true,
    );
  });

  it("rejects non-UTC timestamps", () => {
    const r = validator.validate("job-envelope.schema.json", {
      ...envelope,
      dispatchedAt: "2026-12-10T10:15:30+05:30",
    });
    expect(r.ok).toBe(false);
  });

  it("rejects unknown properties and unknown queues", () => {
    expect(
      validator.validate("job-envelope.schema.json", { ...envelope, extra: 1 })
        .ok,
    ).toBe(false);
    expect(
      validator.validate("job-envelope.schema.json", {
        ...envelope,
        queue: "gpu",
      }).ok,
    ).toBe(false);
  });

  it("rejects path traversal in artifact storage keys and script paths", () => {
    const artifact = {
      id: uuid,
      projectId: uuid,
      kind: "SCREENSHOT",
      storageArea: "EVIDENCE",
      storageKey: "run-1/step-1.png",
      contentType: "image/png",
      sizeBytes: 10,
      sha256: "a".repeat(64),
      createdAt: now,
    };
    expect(validator.validate("artifact.schema.json", artifact).ok).toBe(true);
    for (const bad of [
      "../etc/passwd",
      "a/../../b",
      "/abs/path",
      "a\\b",
      "a//b",
      ".",
      "x/./y",
    ]) {
      expect(
        validator.validate("artifact.schema.json", {
          ...artifact,
          storageKey: bad,
        }).ok,
        bad,
      ).toBe(false);
    }
    const script = {
      id: uuid,
      projectId: uuid,
      language: "TYPESCRIPT",
      framework: "PLAYWRIGHT",
      path: "tests/login/login.spec.ts",
      status: "DRAFT",
      currentVersion: 1,
      contentSha256: "b".repeat(64),
      createdAt: now,
      updatedAt: now,
    };
    expect(validator.validate("test-script.schema.json", script).ok).toBe(true);
    expect(
      validator.validate("test-script.schema.json", {
        ...script,
        path: "../login.spec.ts",
      }).ok,
    ).toBe(false);
  });

  it("validates $defs of the worker protocol", () => {
    expect(
      validator.validate(
        "worker-protocol.schema.json",
        { workerId: "w-1:abc", outcome: "SUCCEEDED" },
        "CompleteRequest",
      ).ok,
    ).toBe(true);
    expect(
      validator.validate(
        "worker-protocol.schema.json",
        { workerId: "w-1:abc", outcome: "DONE" },
        "CompleteRequest",
      ).ok,
    ).toBe(false);
  });

  it("validates Phase 10 schedules, notifications and CI gates", () => {
    const recurring = {
      name: "nightly",
      environmentId: uuid,
      kind: "EXPLORATION",
      cronExpression: "0 3 * * *",
      timezone: "Asia/Kolkata",
      missedPolicy: "SKIP",
      exploration: { environmentId: uuid, url: "https://app.example.com/" },
    };
    expect(validator.validate("execution.schema.json", recurring, "ScheduleInput").ok).toBe(true);
    expect(
      validator.validate("execution.schema.json", { ...recurring, missedPolicy: "LATER" }, "ScheduleInput").ok,
    ).toBe(false);
    expect(
      validator.validate(
        "notification.schema.json",
        { name: "ops", url: "https://hooks.example.com/q", topics: ["TESTS_FAILED"] },
        "NotificationChannelInput",
      ).ok,
    ).toBe(true);
    expect(
      validator.validate(
        "notification.schema.json",
        { name: "ops", url: "ftp://hooks.example.com", topics: ["EVERYTHING"] },
        "NotificationChannelInput",
      ).ok,
    ).toBe(false);
    const gate = {
      runId: uuid,
      state: "COMPLETED",
      finished: true,
      passed: false,
      passRate: 90,
      executed: 10,
      failed: 1,
      flaky: 0,
      notRun: 0,
      reasons: ["1 failed test(s); at most 0 allowed"],
    };
    expect(validator.validate("execution.schema.json", gate, "CiGateResult").ok).toBe(true);
    expect(validator.validate("execution.schema.json", { ...gate, passRate: 120 }, "CiGateResult").ok).toBe(false);
    expect(
      validator.validate("analytics.schema.json", { p50: 5, p95: 9, max: 10, samples: 3, sampled: false }, "Percentiles").ok,
    ).toBe(true);
  });

  it("assert throws a ContractValidationError with issue paths", () => {
    expect(() =>
      validator.assert("job-envelope.schema.json", {
        ...envelope,
        jobId: "nope",
      }),
    ).toThrow(ContractValidationError);
  });

  it("fails loudly for unknown schemas", () => {
    expect(() => validator.validate("nope.schema.json", {})).toThrow(
      /Unknown contract schema/,
    );
  });
});

describe("job state machine", () => {
  it("covers all eight states", () => {
    expect([...JOB_STATES].sort()).toEqual(
      [
        "CANCELLED",
        "CANCELLING",
        "FAILED",
        "PARTIALLY_SUCCEEDED",
        "PAUSED",
        "QUEUED",
        "RUNNING",
        "SUCCEEDED",
      ].sort(),
    );
  });

  it("matches the JobState enum in common.schema.json", () => {
    const common = readSchemaFile<{ $defs: { JobState: { enum: string[] } } }>(
      "common.schema.json",
    );
    expect([...JOB_STATES].sort()).toEqual(
      [...common.$defs.JobState.enum].sort(),
    );
  });

  it("has no transitions out of terminal states", () => {
    for (const terminal of TERMINAL_JOB_STATES) {
      for (const to of JOB_STATES)
        expect(canTransition(terminal, to)).toBe(false);
    }
  });

  it("allows the normal lifecycle and rejects shortcuts", () => {
    expect(canTransition("QUEUED", "RUNNING")).toBe(true);
    expect(canTransition("RUNNING", "SUCCEEDED")).toBe(true);
    expect(canTransition("RUNNING", "CANCELLING")).toBe(true);
    expect(canTransition("CANCELLING", "CANCELLED")).toBe(true);
    expect(canTransition("QUEUED", "SUCCEEDED")).toBe(false);
    expect(canTransition("RUNNING", "CANCELLED")).toBe(false);
    expect(() => assertTransition("SUCCEEDED", "RUNNING")).toThrow(
      /Invalid job state transition/,
    );
  });

  it("only references known states", () => {
    const doc = readSchemaFile<{ transitions: Record<string, string[]> }>(
      "job-states.json",
    );
    for (const [from, tos] of Object.entries(doc.transitions)) {
      expect(JOB_STATES).toContain(from);
      for (const to of tos) expect(JOB_STATES).toContain(to);
    }
  });
});

describe("stream topology", () => {
  it("defines a stream for every Queue enum value", () => {
    const common = readSchemaFile<{ $defs: { Queue: { enum: string[] } } }>(
      "common.schema.json",
    );
    expect([...QUEUES].sort()).toEqual([...common.$defs.Queue.enum].sort());
    for (const q of QUEUES) expect(queueStream(q).stream).toBe(`qai:jobs:${q}`);
  });
});
