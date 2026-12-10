import Anthropic from "@anthropic-ai/sdk";
import OpenAI from "openai";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AiError } from "../src/gateway/errors.js";
import { AnthropicAdapter } from "../src/gateway/providers/anthropic.js";
import { GeminiAdapter } from "../src/gateway/providers/gemini.js";
import { OpenAiAdapter } from "../src/gateway/providers/openai.js";
import type { ProviderRequest } from "../src/gateway/types.js";

// The adapters run through the real SDKs; only the HTTP transport is replaced (no network, no real keys).
const KEY = "test-key"; // secret-scan:allow (placeholder, never sent anywhere)

const request = (over: Partial<ProviderRequest> = {}): ProviderRequest => ({
  model: "model-x",
  system: "sys",
  messages: [{ role: "user", content: "hello" }],
  maxOutputTokens: 100,
  outputSchema: {
    name: "Out",
    schema: { type: "object", additionalProperties: false, properties: {} },
  },
  timeoutMs: 5_000,
  signal: new AbortController().signal,
  ...over,
});

type Captured = { url: string; body: Record<string, unknown> };

function fetchStub(
  respond: () => Response,
  captured: Captured[],
): typeof fetch {
  return async (input, init) => {
    const body =
      typeof init?.body === "string"
        ? (JSON.parse(init.body) as Record<string, unknown>)
        : {};
    captured.push({
      url: String(input instanceof Request ? input.url : input),
      body,
    });
    return respond();
  };
}

function sse(events: Array<Record<string, unknown>>): Response {
  const text = events
    .map((e) => `event: ${String(e["type"])}\ndata: ${JSON.stringify(e)}\n\n`)
    .join("");
  return new Response(text, {
    status: 200,
    headers: { "content-type": "text/event-stream" },
  });
}

const json = (
  status: number,
  body: unknown,
  headers: Record<string, string> = {},
): Response =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json", ...headers },
  });

afterEach(() => vi.unstubAllGlobals());

describe("AnthropicAdapter", () => {
  it("streams a structured answer and maps usage", async () => {
    const captured: Captured[] = [];
    const client = new Anthropic({
      apiKey: KEY,
      maxRetries: 0,
      fetch: fetchStub(
        () =>
          sse([
            {
              type: "message_start",
              message: {
                id: "msg_1",
                type: "message",
                role: "assistant",
                model: "model-x",
                content: [],
                stop_reason: null,
                stop_sequence: null,
                usage: {
                  input_tokens: 10,
                  output_tokens: 1,
                  cache_read_input_tokens: 4,
                  cache_creation_input_tokens: 2,
                },
              },
            },
            {
              type: "content_block_start",
              index: 0,
              content_block: { type: "text", text: "" },
            },
            {
              type: "content_block_delta",
              index: 0,
              delta: { type: "text_delta", text: '{"ok":true}' },
            },
            { type: "content_block_stop", index: 0 },
            {
              type: "message_delta",
              delta: { stop_reason: "end_turn", stop_sequence: null },
              usage: { output_tokens: 7 },
            },
            { type: "message_stop" },
          ]),
        captured,
      ),
    });
    const res = await new AnthropicAdapter(KEY, client).send(
      request({ cacheSystemPrompt: true }),
    );
    expect(res.text).toBe('{"ok":true}');
    expect(res.stopReason).toBe("end");
    expect(res.usage).toEqual({
      inputTokens: 10,
      outputTokens: 7,
      cacheReadTokens: 4,
      cacheWriteTokens: 2,
    });
    expect(captured[0]?.body).toMatchObject({
      model: "model-x",
      max_tokens: 100,
      stream: true,
    });
    expect(JSON.stringify(captured[0]?.body)).toContain("json_schema");
  });

  it("maps 429 with Retry-After to a retryable RATE_LIMITED error", async () => {
    const client = new Anthropic({
      apiKey: KEY,
      maxRetries: 0,
      fetch: fetchStub(
        () =>
          json(
            429,
            {
              type: "error",
              error: { type: "rate_limit_error", message: "slow down" },
            },
            { "retry-after": "3" },
          ),
        [],
      ),
    });
    const err = await new AnthropicAdapter(KEY, client)
      .send(request())
      .catch((e: unknown) => e);
    expect(err).toBeInstanceOf(AiError);
    expect(err).toMatchObject({
      code: "RATE_LIMITED",
      retryAfterMs: 3_000,
      retryable: true,
    });
  });
});

describe("OpenAiAdapter", () => {
  it("sends a strict JSON schema and maps cached tokens", async () => {
    const captured: Captured[] = [];
    const client = new OpenAI({
      apiKey: KEY,
      maxRetries: 0,
      fetch: fetchStub(
        () =>
          json(200, {
            id: "c1",
            object: "chat.completion",
            created: 1,
            model: "model-x",
            choices: [
              {
                index: 0,
                finish_reason: "stop",
                message: {
                  role: "assistant",
                  content: '{"ok":1}',
                  refusal: null,
                },
              },
            ],
            usage: {
              prompt_tokens: 20,
              completion_tokens: 5,
              total_tokens: 25,
              prompt_tokens_details: { cached_tokens: 8 },
            },
          }),
        captured,
      ),
    });
    const res = await new OpenAiAdapter(KEY, client).send(request());
    expect(res.text).toBe('{"ok":1}');
    expect(res.usage).toMatchObject({
      inputTokens: 12,
      cacheReadTokens: 8,
      outputTokens: 5,
    });
    expect(captured[0]?.body["response_format"]).toMatchObject({
      type: "json_schema",
      json_schema: { strict: true },
    });
  });

  it("maps authentication failures to a non-retryable error", async () => {
    const client = new OpenAI({
      apiKey: KEY,
      maxRetries: 0,
      fetch: fetchStub(
        () =>
          json(401, {
            error: { message: "bad key", type: "invalid_request_error" },
          }),
        [],
      ),
    });
    await expect(
      new OpenAiAdapter(KEY, client).send(request()),
    ).rejects.toMatchObject({
      code: "AUTHENTICATION",
      retryable: false,
    });
  });
});

describe("GeminiAdapter", () => {
  it("returns text without thought parts and counts thinking as output", async () => {
    const captured: Captured[] = [];
    vi.stubGlobal(
      "fetch",
      fetchStub(
        () =>
          json(200, {
            candidates: [
              {
                content: {
                  role: "model",
                  parts: [
                    { text: "thinking...", thought: true },
                    { text: '{"ok":2}' },
                  ],
                },
                finishReason: "STOP",
              },
            ],
            usageMetadata: {
              promptTokenCount: 30,
              candidatesTokenCount: 4,
              thoughtsTokenCount: 6,
              cachedContentTokenCount: 10,
            },
          }),
        captured,
      ),
    );
    const res = await new GeminiAdapter(KEY).send(request());
    expect(res.text).toBe('{"ok":2}');
    expect(res.usage).toEqual({
      inputTokens: 20,
      outputTokens: 10,
      cacheReadTokens: 10,
      cacheWriteTokens: 0,
    });
    expect(JSON.stringify(captured[0]?.body)).toContain("responseJsonSchema");
  });

  it("maps 503 to OVERLOADED", async () => {
    vi.stubGlobal(
      "fetch",
      fetchStub(
        () =>
          json(503, {
            error: { code: 503, message: "busy", status: "UNAVAILABLE" },
          }),
        [],
      ),
    );
    await expect(new GeminiAdapter(KEY).send(request())).rejects.toMatchObject({
      code: "OVERLOADED",
    });
  });
});
