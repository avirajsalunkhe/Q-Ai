import { describe, expect, it } from "vitest";
import {
  chartCounts,
  isActive,
  passRate,
  selectionFor,
  splitList,
  type RunCounts,
} from "@/lib/executions";

const counts = (over: Partial<RunCounts>): RunCounts => ({
  selected: 0,
  executed: 0,
  passed: 0,
  failed: 0,
  skipped: 0,
  timedOut: 0,
  interrupted: 0,
  flaky: 0,
  notRun: 0,
  retries: 0,
  ...over,
});

describe("execution helpers", () => {
  it("computes the pass rate over executed tests, flaky counting as passed and retries ignored", () => {
    expect(passRate(counts({}))).toBeNull();
    expect(
      passRate(
        counts({
          passed: 6,
          flaky: 1,
          failed: 2,
          timedOut: 1,
          retries: 9,
          skipped: 5,
        }),
      ),
    ).toBe(70);
  });

  it("maps counts to the result chart: not run with skipped, interrupted as error", () => {
    expect(
      chartCounts(
        counts({
          selected: 9,
          skipped: 1,
          notRun: 2,
          interrupted: 3,
          timedOut: 1,
        }),
      ),
    ).toEqual({
      total: 9,
      passed: 0,
      failed: 0,
      skipped: 3,
      flaky: 0,
      error: 3,
      timedOut: 1,
    });
  });

  it("builds selections from free text", () => {
    expect(splitList(" a, b  a\nc ")).toEqual(["a", "b", "c"]);
    expect(selectionFor("TAGS", "smoke, checkout")).toEqual({
      mode: "TAGS",
      tags: ["smoke", "checkout"],
    });
    expect(selectionFor("CATEGORY", "ui")).toEqual({
      mode: "CATEGORY",
      categories: ["ui"],
    });
    expect(selectionFor("PROJECT", "ignored")).toEqual({ mode: "PROJECT" });
  });

  it("knows which run states are still active", () => {
    expect(isActive("CANCELLING")).toBe(true);
    expect(isActive("PARTIALLY_COMPLETED")).toBe(false);
  });
});
