import { describe, expect, it } from "vitest";
import {
  MAX_DIFF_CELLS,
  buildTree,
  diagnosticsFor,
  diffLines,
  tokenize,
  type RepositoryEntry,
} from "../src/lib/scripts";

function entry(path: string): RepositoryEntry {
  return {
    scriptId: path,
    path,
    kind: path.endsWith(".spec.ts") ? "SPEC" : "CONFIG",
    status: "ACTIVE",
    currentVersion: 1,
    contentSha256: "a".repeat(64),
    sizeBytes: 1,
    source: "GENERATED",
    caseCount: 0,
    updatedAt: "2026-12-11T00:00:00Z",
  };
}

describe("repository tree", () => {
  it("nests folders, lists folders before files and keeps every file", () => {
    const tree = buildTree(
      [
        "ui/inventory/rendering.spec.ts",
        "playwright.config.ts",
        "ui/inventory/functionality.spec.ts",
        "fixtures/index.ts",
      ].map(entry),
    );
    expect(tree.children.map((c) => c.name)).toEqual([
      "fixtures",
      "ui",
      "playwright.config.ts",
    ]);
    const inventory = tree.children[1]!.children[0]!;
    expect(inventory.path).toBe("ui/inventory");
    expect(inventory.children.map((c) => c.name)).toEqual([
      "functionality.spec.ts",
      "rendering.spec.ts",
    ]);
    expect(inventory.children[0]!.entry?.path).toBe(
      "ui/inventory/functionality.spec.ts",
    );
  });
});

describe("highlighter", () => {
  it("is lossless and classifies keywords, strings, comments and numbers", () => {
    const src =
      'import { test } from "@playwright/test";\n// note\nconst n = 42; // x\nconst s = `a\\`b`;\n';
    const tokens = tokenize(src);
    expect(tokens.map((t) => t.text).join("")).toBe(src);
    const typeOf = (text: string) => tokens.find((t) => t.text === text)?.type;
    expect(typeOf("import")).toBe("keyword");
    expect(typeOf('"@playwright/test"')).toBe("string");
    expect(typeOf("// note")).toBe("comment");
    expect(typeOf("42")).toBe("number");
    expect(typeOf("`a\\`b`")).toBe("string");
  });

  it("does not treat a URL inside a string as a comment", () => {
    const tokens = tokenize('const u = "a//b";');
    expect(tokens.find((t) => t.type === "comment")).toBeUndefined();
  });
});

describe("line diff", () => {
  it("keeps common lines and marks additions and removals with line numbers", () => {
    const out = diffLines("a\nb\nc", "a\nx\nc");
    expect(out).toEqual([
      { kind: "same", text: "a", from: 1, to: 1 },
      { kind: "removed", text: "b", from: 2 },
      { kind: "added", text: "x", to: 2 },
      { kind: "same", text: "c", from: 3, to: 3 },
    ]);
    expect(diffLines("same", "same").every((l) => l.kind === "same")).toBe(
      true,
    );
  });

  it("stays bounded on huge inputs", () => {
    const big = Array.from(
      { length: Math.ceil(Math.sqrt(MAX_DIFF_CELLS)) + 1 },
      (_, i) => `l${i}`,
    ).join("\n");
    const out = diffLines(big, `${big}\nmore`);
    expect(out.some((l) => l.kind === "same")).toBe(false);
  });
});

describe("diagnostics", () => {
  it("filters by file and puts errors first, then by line", () => {
    const d = diagnosticsFor(
      [
        {
          check: "eslint",
          severity: "WARNING",
          path: "a.ts",
          line: 1,
          message: "w",
        },
        {
          check: "typescript",
          severity: "ERROR",
          path: "a.ts",
          line: 9,
          message: "e9",
        },
        {
          check: "typescript",
          severity: "ERROR",
          path: "a.ts",
          line: 2,
          message: "e2",
        },
        {
          check: "typescript",
          severity: "ERROR",
          path: "b.ts",
          line: 1,
          message: "other",
        },
      ],
      "a.ts",
    );
    expect(d.map((x) => x.message)).toEqual(["e2", "e9", "w"]);
  });
});
