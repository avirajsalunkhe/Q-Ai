/** Pure helpers for interpreting Spring Boot actuator health responses. */

export type HealthStatus = "UP" | "DOWN" | "OUT_OF_SERVICE" | "UNKNOWN";
export type Tone = "success" | "warning" | "danger" | "neutral";

export interface ComponentHealth {
  name: string;
  status: HealthStatus;
}

export interface HealthSummary {
  status: HealthStatus;
  components: ComponentHealth[];
}

const STATUSES: readonly HealthStatus[] = [
  "UP",
  "DOWN",
  "OUT_OF_SERVICE",
  "UNKNOWN",
];

function toStatus(value: unknown): HealthStatus {
  return typeof value === "string" &&
    (STATUSES as readonly string[]).includes(value)
    ? (value as HealthStatus)
    : "UNKNOWN";
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** Accepts any JSON body; components are only present when the backend shows details (dev profile). */
export function summarizeHealth(body: unknown): HealthSummary {
  if (!isRecord(body)) {
    return { status: "UNKNOWN", components: [] };
  }
  const components: ComponentHealth[] = [];
  if (isRecord(body.components)) {
    for (const [name, value] of Object.entries(body.components)) {
      components.push({
        name,
        status: isRecord(value) ? toStatus(value.status) : "UNKNOWN",
      });
    }
    components.sort((a, b) => a.name.localeCompare(b.name));
  }
  return { status: toStatus(body.status), components };
}

export function toneFor(status: HealthStatus): Tone {
  switch (status) {
    case "UP":
      return "success";
    case "DOWN":
      return "danger";
    case "OUT_OF_SERVICE":
      return "warning";
    default:
      return "neutral";
  }
}
