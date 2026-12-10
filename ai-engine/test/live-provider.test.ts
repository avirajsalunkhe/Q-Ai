import { describe, expect, it } from "vitest";
import { defaultAdapterFactory } from "../src/gateway/providers/index.js";
import { parseJson } from "../src/gateway/gateway.js";
import type { Adapter } from "../src/gateway/types.js";

/**
 * Optional live smoke test against a real provider. Skipped unless all three variables are set explicitly:
 * QAI_LIVE_AI_ADAPTER (ANTHROPIC | OPENAI | GEMINI), QAI_LIVE_AI_MODEL, QAI_LIVE_AI_API_KEY.
 * It sends one tiny structured-output request (a few tokens, billed by the provider).
 */
const adapter = process.env["QAI_LIVE_AI_ADAPTER"] as Adapter | undefined;
const model = process.env["QAI_LIVE_AI_MODEL"];
const apiKey = process.env["QAI_LIVE_AI_API_KEY"];
const enabled = Boolean(
  adapter &&
  model &&
  apiKey &&
  ["ANTHROPIC", "OPENAI", "GEMINI"].includes(adapter ?? ""),
);

describe.skipIf(!enabled)("live provider smoke", () => {
  it("returns schema-shaped JSON with usage", async () => {
    const client = defaultAdapterFactory(adapter as Adapter, apiKey ?? "");
    const res = await client.send({
      model: model ?? "",
      system: "Answer with JSON only.",
      messages: [{ role: "user", content: 'Return {"status":"ok"}.' }],
      maxOutputTokens: 256,
      outputSchema: {
        name: "Smoke",
        schema: {
          type: "object",
          additionalProperties: false,
          required: ["status"],
          properties: { status: { type: "string" } },
        },
      },
      timeoutMs: 60_000,
      signal: AbortSignal.timeout(90_000),
    });
    expect(parseJson(res.text)).toMatchObject({ status: expect.any(String) });
    expect(res.usage.inputTokens + res.usage.cacheReadTokens).toBeGreaterThan(
      0,
    );
    expect(res.usage.outputTokens).toBeGreaterThan(0);
  }, 120_000);
});
