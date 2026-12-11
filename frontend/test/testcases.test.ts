import { describe, expect, it } from "vitest";
import {
  EMPTY_FORM,
  TEST_CASE_STATUSES,
  TRANSITIONS,
  automationBlockers,
  changeText,
  fromForm,
  generationSourceLabel,
  toForm,
  type TestCaseContent,
  type TestCaseDetail,
} from "../src/lib/testcases";
import { coverageText } from "../src/pages/dashboard/CoveragePage";

const content: TestCaseContent = {
  title: "Login succeeds",
  description: "Valid user signs in",
  category: "FUNCTIONAL",
  subcategory: "POSITIVE",
  priority: "P1",
  severity: "MAJOR",
  tags: ["auth", "smoke"],
  preconditions: ["A user exists"],
  testData: [{ name: "user", description: "a valid account", sensitive: true }],
  steps: [
    { action: "Open /login" },
    {
      action: "Submit valid credentials",
      expected: "Dashboard opens",
      basis: "OBSERVED",
    },
  ],
  expectedResults: [
    { text: "Dashboard opens", basis: "OBSERVED" },
    { text: "Welcome banner shows", basis: "INFERRED" },
  ],
  evidenceRefs: [{ kind: "PAGE", id: "p1", label: "Login" }],
  requiredRole: "member",
  environmentRestrictions: ["non-production"],
  mutationRisk: "NONE",
  automationFeasibility: "AUTOMATABLE",
  confidence: "HIGH",
  dependencies: [],
  assumptions: ["The banner text is stable"],
};

describe("case form", () => {
  it("round-trips content through the editing form", () => {
    const back = fromForm(toForm(content), content);
    expect(back).toEqual({
      ...content,
      evidenceRefs: [{ kind: "PAGE", id: "p1" }],
    });
  });

  it("parses step and result bases, defaulting expectations to DOCUMENTED", () => {
    const c = fromForm({
      ...EMPTY_FORM,
      title: " T ",
      steps: "Click save => [observed] Saved\n\nClick back\nOpen list => Shown",
      expectedResults: "List refreshes\n[UNKNOWN] Toast fades",
      tags: "a; b, c",
    });
    expect(c.title).toBe("T");
    expect(c.steps).toEqual([
      { action: "Click save", expected: "Saved", basis: "OBSERVED" },
      { action: "Click back" },
      { action: "Open list", expected: "Shown", basis: "DOCUMENTED" },
    ]);
    expect(c.expectedResults).toEqual([
      { text: "List refreshes", basis: "DOCUMENTED" },
      { text: "Toast fades", basis: "UNKNOWN" },
    ]);
    expect(c.tags).toEqual(["a", "b", "c"]);
    expect(c.description).toBeUndefined();
    expect(c.requiredRole).toBeUndefined();
    expect(c.testData).toEqual([]);
  });
});

describe("lifecycle", () => {
  it("defines transitions for every status and never leaves ARCHIVED", () => {
    for (const s of TEST_CASE_STATUSES) expect(TRANSITIONS[s]).toBeDefined();
    expect(TRANSITIONS.ARCHIVED).toEqual([]);
    expect(TRANSITIONS.DRAFT).not.toContain("AUTOMATED");
  });

  it("lists why a case cannot be marked automated", () => {
    const detail = { content, scriptCount: 1 } as TestCaseDetail;
    expect(automationBlockers(detail)).toEqual([]);
    const weak = {
      scriptCount: 0,
      content: {
        ...content,
        confidence: "LOW",
        automationFeasibility: "MANUAL_ONLY",
        steps: [{ action: "x" }],
        expectedResults: [{ text: "y", basis: "INFERRED" }],
      },
    } as TestCaseDetail;
    expect(automationBlockers(weak)).toHaveLength(4);
  });
});

describe("display helpers", () => {
  it("formats change values", () => {
    expect(changeText(undefined)).toBe("—");
    expect(changeText("")).toBe("—");
    expect(changeText("P1")).toBe("P1");
    expect(changeText(["a"])).toBe('["a"]');
  });

  it("never reports an empty set as covered", () => {
    expect(coverageText({ total: 0, covered: 0 })).toBe("none recorded");
    expect(coverageText({ total: 3, covered: 2 })).toBe("2 of 3 (66%)");
    expect(coverageText({ total: 3, covered: 3 })).toBe("3 of 3 (100%)");
  });
});

describe("generation source label", () => {
  it("never labels rule output as AI output", () => {
    // Asked for AI, but no usable provider: only the evidence rules ran.
    expect(generationSourceLabel({ ai: "NO_PROVIDER", input: { useAi: true } })).toBe(
      "Evidence rules only (no usable AI provider)",
    );
    expect(generationSourceLabel({ ai: "FAILED", input: { useAi: true } })).toBe(
      "Evidence rules only (AI agents failed)",
    );
    expect(generationSourceLabel({ ai: "NO_AGENTS", input: {} })).toBe(
      "Evidence rules only (no AI agents selected)",
    );
    expect(generationSourceLabel({ ai: "USED", input: { useAi: true } })).toBe("Evidence rules + AI agents");
    expect(generationSourceLabel({ ai: "NOT_REQUESTED", input: { useAi: false } })).toBe("Evidence rules only");
  });

  it("does not guess before the job reports what ran", () => {
    expect(generationSourceLabel({ input: { useAi: true } })).toBe("Not reported yet");
    expect(generationSourceLabel({ input: { useAi: false } })).toBe("Evidence rules only");
  });
});