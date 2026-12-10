import { describe, expect, it } from "vitest";
import { resultSegments } from "../src/components/charts";
import {
  compactNumber,
  formatDuration,
  humanize,
  percent,
  relativeTime,
} from "../src/lib/format";
import { resolveTheme, storedTheme } from "../src/lib/theme";
import type { ModuleNode, PlatformEvent, TrendDay } from "../src/lib/types";
import { hasActivity, trendsCsv } from "../src/pages/dashboard/AnalyticsPages";
import { query } from "../src/pages/dashboard/common";
import { visibleNodes } from "../src/pages/dashboard/ExplorerPage";
import { allowedActions } from "../src/pages/dashboard/JobControls";
import { EMPTY_FILTER, matchesFilter } from "../src/pages/dashboard/LogView";
import { toStudioRequest } from "../src/pages/dashboard/StudioPage";

describe("format helpers", () => {
  it("returns null instead of a fake percentage when there is nothing to measure", () => {
    expect(percent(0, 0)).toBeNull();
    expect(percent(1, 3)).toBe(33.3);
  });

  it("formats durations, compact numbers, relative times and codes", () => {
    expect(formatDuration(450)).toBe("450 ms");
    expect(formatDuration(65_000)).toBe("1m 5s");
    expect(formatDuration(3_720_000)).toBe("1h 2m");
    expect(compactNumber(1234)).toBe("1.2K");
    const now = Date.parse("2026-12-10T12:00:00Z");
    expect(relativeTime("2026-12-10T11:55:00Z", now)).toBe("5 min ago");
    expect(relativeTime(undefined, now)).toBe("never");
    expect(humanize("PARTIALLY_SUCCEEDED")).toBe("Partially succeeded");
  });
});

describe("theme", () => {
  it("resolves the system choice from the OS preference", () => {
    expect(resolveTheme("system", true)).toBe("dark");
    expect(resolveTheme("system", false)).toBe("light");
    expect(resolveTheme("light", true)).toBe("light");
  });

  it("treats unknown stored values as system", () => {
    expect(storedTheme({ getItem: () => "purple" })).toBe("system");
    expect(storedTheme({ getItem: () => "dark" })).toBe("dark");
  });
});

describe("query", () => {
  it("skips empty values and encodes the rest", () => {
    expect(query({ a: "", b: undefined, c: null, d: 0, e: "x y" })).toBe(
      "?d=0&e=x+y",
    );
    expect(query({})).toBe("");
  });
});

describe("job controls", () => {
  const job = (
    state: string,
    flags: Partial<{ cancelRequested: boolean; pauseRequested: boolean }> = {},
  ) =>
    allowedActions({
      state: state as never,
      cancelRequested: flags.cancelRequested ?? false,
      pauseRequested: flags.pauseRequested ?? false,
    });

  it("offers only the transitions the backend accepts", () => {
    expect(job("QUEUED")).toEqual({ pause: true, resume: false, cancel: true });
    expect(job("PAUSED")).toEqual({ pause: false, resume: true, cancel: true });
    expect(job("RUNNING")).toEqual({
      pause: true,
      resume: false,
      cancel: true,
    });
    expect(job("RUNNING", { pauseRequested: true })).toEqual({
      pause: false,
      resume: true,
      cancel: true,
    });
    expect(job("RUNNING", { cancelRequested: true })).toEqual({
      pause: false,
      resume: false,
      cancel: false,
    });
    for (const terminal of [
      "SUCCEEDED",
      "FAILED",
      "CANCELLED",
      "PARTIALLY_SUCCEEDED",
      "CANCELLING",
    ]) {
      expect(job(terminal)).toEqual({
        pause: false,
        resume: false,
        cancel: false,
      });
    }
  });
});

describe("log filter", () => {
  const e: PlatformEvent = {
    eventId: "e",
    eventType: "job.state_changed",
    timestamp: "2026-12-10T00:00:00Z",
    projectId: "p",
    agentId: "explorer",
    moduleName: "Checkout",
    stage: "EXPLORATION",
    severity: "WARN",
    message: "Retrying page load",
    sequenceNumber: 1,
  };

  it("filters by minimum severity, stage, agent and text", () => {
    expect(matchesFilter(e, EMPTY_FILTER)).toBe(true);
    expect(matchesFilter(e, { ...EMPTY_FILTER, minSeverity: "WARN" })).toBe(
      true,
    );
    expect(matchesFilter(e, { ...EMPTY_FILTER, minSeverity: "ERROR" })).toBe(
      false,
    );
    expect(matchesFilter(e, { ...EMPTY_FILTER, stage: "EXECUTION" })).toBe(
      false,
    );
    expect(matchesFilter(e, { ...EMPTY_FILTER, agentId: "other" })).toBe(false);
    expect(matchesFilter(e, { ...EMPTY_FILTER, q: "checkout" })).toBe(true);
    expect(matchesFilter(e, { ...EMPTY_FILTER, q: "nothing" })).toBe(false);
  });
});

describe("studio request", () => {
  it("omits blank optional fields and trims text", () => {
    const r = toStudioRequest({
      environmentId: "env",
      url: " https://app.example.test/ ",
      moduleName: "  ",
      prompt: "",
      authProfileId: "",
      categories: ["SMOKE"],
      explorationDepth: 2,
      provider: "anthropic",
      model: " claude-sonnet-5-5 ",
      maxTokens: 5000,
      browsers: ["CHROMIUM"],
      width: 1280,
      height: 720,
      headless: true,
      maxRunMinutes: 10,
      mode: "READ_ONLY",
      mutationApproved: false,
    });
    expect(r).not.toHaveProperty("moduleName");
    expect(r).not.toHaveProperty("prompt");
    expect(r).not.toHaveProperty("authProfileId");
    expect(r).not.toHaveProperty("mutationApproved");
    expect(r.url).toBe("https://app.example.test/");
    expect(r.model).toBe("claude-sonnet-5-5");
    expect(r.viewport).toEqual({ width: 1280, height: 720 });
  });
});

describe("explorer tree", () => {
  const node = (id: string, children: ModuleNode[] = []): ModuleNode => ({
    id,
    key: id,
    name: id,
    source: "DISCOVERED",
    status: "ACTIVE",
    changeStatus: "UNKNOWN",
    pageCount: 0,
    testCaseCount: 0,
    scriptCount: 0,
    categories: [],
    children,
  });

  it("flattens only expanded branches, with depth", () => {
    const tree = [
      node("a", [node("a1", [node("a1x")]), node("a2")]),
      node("b"),
    ];
    expect(visibleNodes(tree, new Set()).map((r) => r.node.id)).toEqual([
      "a",
      "b",
    ]);
    expect(
      visibleNodes(tree, new Set(["a", "a1"])).map((r) => [r.node.id, r.depth]),
    ).toEqual([
      ["a", 0],
      ["a1", 1],
      ["a1x", 2],
      ["a2", 1],
      ["b", 0],
    ]);
  });
});

describe("charts and reports", () => {
  const day = (date: string, passed = 0): TrendDay => ({
    date,
    passed,
    failed: 0,
    skipped: 0,
    flaky: 0,
    otherResults: 0,
    jobsCreated: 0,
    jobsFailed: 0,
    totalTokens: 0,
    estimatedCostUsd: 0,
  });

  it("reports error and timed-out results together and keeps zero segments", () => {
    const s = resultSegments({
      total: 5,
      passed: 1,
      failed: 1,
      skipped: 1,
      flaky: 0,
      error: 1,
      timedOut: 1,
    });
    expect(s.map((x) => [x.key, x.value])).toEqual([
      ["passed", 1],
      ["failed", 1],
      ["flaky", 0],
      ["error", 2],
      ["skipped", 1],
    ]);
  });

  it("detects an empty window and exports the days unchanged as CSV", () => {
    expect(hasActivity([day("2026-12-09"), day("2026-12-10")])).toBe(false);
    expect(hasActivity([day("2026-12-10", 3)])).toBe(true);
    const csv = trendsCsv([day("2026-12-10", 3)])
      .trim()
      .split("\n");
    expect(csv[0]).toMatch(/^date,passed,failed/);
    expect(csv[1]).toBe("2026-12-10,3,0,0,0,0,0,0,0,0");
  });
});
