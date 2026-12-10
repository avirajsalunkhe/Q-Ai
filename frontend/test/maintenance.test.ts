import { describe, expect, it } from "vitest";
import {
  analysisLabel,
  flakyDecisions,
  flakyRate,
  isProtectedBranch,
  summarizeCounts,
} from "../src/lib/maintenance";

describe("maintenance helpers", () => {
  it("summarizes change counts largest first and says when nothing changed", () => {
    expect(summarizeCounts({ LOCATOR: 1, BUSINESS_RULE: 3, VISUAL: 0 })).toBe(
      "3 business rule, 1 locator",
    );
    expect(summarizeCounts({})).toBe("no changes");
  });

  it("never presents an inference as confirmed", () => {
    expect(analysisLabel({ basis: "INFERENCE", review: "UNREVIEWED" })).toBe(
      "Inference (unconfirmed)",
    );
    expect(analysisLabel({ basis: "SIGNAL", review: "UNREVIEWED" })).toBe(
      "Observed",
    );
    expect(analysisLabel({ basis: "INFERENCE", review: "CONFIRMED" })).toBe(
      "Confirmed by a reviewer",
    );
  });

  it("computes the flaky rate without dividing by zero", () => {
    expect(flakyRate({ runsObserved: 0, flakyRuns: 0 })).toBe(0);
    expect(flakyRate({ runsObserved: 3, flakyRuns: 1 })).toBe(33);
  });

  it("offers only person decisions, never an automatic disable", () => {
    expect(flakyDecisions("FLAKY")).toEqual(["QUARANTINED", "INVESTIGATING"]);
    expect(flakyDecisions("QUARANTINED")).toEqual([
      "INVESTIGATING",
      "RESTORED",
    ]);
    expect(flakyDecisions("STABLE")).toEqual(["QUARANTINED"]);
  });

  it("matches protected branches exactly or by prefix pattern", () => {
    const protectedBranches = ["main", "master", "release/*"];
    expect(isProtectedBranch("main", protectedBranches)).toBe(true);
    expect(isProtectedBranch("release/1.2", protectedBranches)).toBe(true);
    expect(isProtectedBranch("qai/tests", protectedBranches)).toBe(false);
    expect(isProtectedBranch("mainline", protectedBranches)).toBe(false);
  });
});
