import { describe, expect, it } from "vitest";
import { summarizeHealth, toneFor } from "../src/lib/health";

describe("summarizeHealth", () => {
  it("reads overall status and sorted components", () => {
    const summary = summarizeHealth({
      status: "DOWN",
      components: {
        redis: { status: "DOWN" },
        db: { status: "UP" },
        storage: { status: "UP" },
      },
    });
    expect(summary.status).toBe("DOWN");
    expect(summary.components.map((c) => c.name)).toEqual([
      "db",
      "redis",
      "storage",
    ]);
    expect(summary.components[1]?.status).toBe("DOWN");
  });

  it("handles responses without details", () => {
    expect(summarizeHealth({ status: "UP" })).toEqual({
      status: "UP",
      components: [],
    });
  });

  it("degrades unknown or malformed input to UNKNOWN", () => {
    expect(summarizeHealth(null).status).toBe("UNKNOWN");
    expect(summarizeHealth("UP").status).toBe("UNKNOWN");
    expect(summarizeHealth({ status: "WEIRD", components: { x: 1 } })).toEqual({
      status: "UNKNOWN",
      components: [{ name: "x", status: "UNKNOWN" }],
    });
  });
});

describe("toneFor", () => {
  it("maps statuses to badge tones", () => {
    expect(toneFor("UP")).toBe("success");
    expect(toneFor("DOWN")).toBe("danger");
    expect(toneFor("OUT_OF_SERVICE")).toBe("warning");
    expect(toneFor("UNKNOWN")).toBe("neutral");
  });
});
