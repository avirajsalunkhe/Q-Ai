import { describe, expect, it } from "vitest";
import {
  deliveryTone,
  newestSequence,
  percentileText,
  topicLabel,
  TOPICS,
  TOPIC_LABEL,
} from "../src/lib/notifications";
import {
  fromLocalInput,
  toLocalInput,
} from "../src/pages/dashboard/SchedulesPage";

describe("notification helpers", () => {
  it("labels every topic and passes unknown ones through", () => {
    expect(TOPICS).toHaveLength(8);
    for (const t of TOPICS) expect(TOPIC_LABEL[t]).toBeTruthy();
    expect(topicLabel("TESTS_FAILED")).toBe("Tests failed");
    expect(topicLabel("CI_CALLBACK")).toBe("CI_CALLBACK");
  });

  it("maps delivery states to tones", () => {
    expect(deliveryTone("DELIVERED")).toBe("success");
    expect(deliveryTone("RETRYING")).toBe("warning");
    expect(deliveryTone("DEAD")).toBe("danger");
    expect(deliveryTone("PENDING")).toBe("neutral");
  });

  it("finds the newest sequence to mark read", () => {
    expect(newestSequence({ items: [], unread: 0 })).toBeNull();
    const item = (sequenceNumber: number) => ({
      id: String(sequenceNumber),
      eventId: "e",
      sequenceNumber,
      topic: "JOB_FAILED" as const,
      severity: "WARN",
      title: "t",
      body: "b",
      read: false,
      createdAt: "2026-12-11T00:00:00Z",
    });
    expect(
      newestSequence({ items: [item(3), item(9), item(5)], unread: 3 }),
    ).toBe(9);
  });

  it("formats percentiles and says when data is missing or sampled", () => {
    const ms = (n: number) => `${n}ms`;
    expect(percentileText({ samples: 0, sampled: false }, ms)).toBe("no data");
    expect(
      percentileText(
        { p50: 10, p95: 90, max: 99, samples: 20, sampled: false },
        ms,
      ),
    ).toBe("p50 10ms · p95 90ms");
    expect(
      percentileText(
        { p50: 1, p95: 2, max: 3, samples: 20000, sampled: true },
        ms,
      ),
    ).toBe("p50 1ms · p95 2ms (newest 20000)");
  });

  it("round-trips one-time schedule instants through datetime-local values", () => {
    const iso = "2026-12-24T18:30:00.000Z";
    expect(toLocalInput(iso)).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);
    expect(fromLocalInput(toLocalInput(iso))).toBe(iso);
  });
});
