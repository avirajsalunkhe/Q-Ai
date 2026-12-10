import OpenAI, {
  APIConnectionTimeoutError,
  APIError,
  APIUserAbortError,
} from "openai";
import { AiError, fromStatus, isAbort, retryAfterMs } from "../errors.js";
import type {
  ChatMessage,
  ProviderAdapter,
  ProviderRequest,
  ProviderResponse,
  StopReason,
  ToolCall,
} from "../types.js";

/**
 * OpenAI Chat Completions through the official SDK, with strict JSON-schema output and strict function tools.
 * SDK retries are off (the gateway owns them). Reasoning content is never requested or surfaced.
 */
export class OpenAiAdapter implements ProviderAdapter {
  readonly adapter = "OPENAI" as const;
  private readonly client: OpenAI;

  constructor(apiKey: string, client?: OpenAI) {
    this.client = client ?? new OpenAI({ apiKey, maxRetries: 0 });
  }

  async send(req: ProviderRequest): Promise<ProviderResponse> {
    const params: OpenAI.Chat.Completions.ChatCompletionCreateParamsNonStreaming =
      {
        model: req.model,
        max_completion_tokens: req.maxOutputTokens,
        messages: [
          { role: "system", content: req.system },
          ...toMessages(req.messages),
        ],
        ...(req.tools?.length
          ? {
              tools: req.tools.map((t) => ({
                type: "function" as const,
                function: {
                  name: t.name,
                  description: t.description,
                  parameters: t.inputSchema,
                  strict: true,
                },
              })),
              tool_choice: "auto" as const,
            }
          : {}),
        ...(req.outputSchema
          ? {
              response_format: {
                type: "json_schema" as const,
                json_schema: {
                  name: req.outputSchema.name,
                  schema: req.outputSchema.schema,
                  strict: true,
                },
              },
            }
          : {}),
      };
    let completion: OpenAI.Chat.Completions.ChatCompletion;
    try {
      completion = await this.client.chat.completions.create(params, {
        signal: req.signal,
        timeout: req.timeoutMs,
        maxRetries: 0,
      });
    } catch (err) {
      throw translate(err, req.signal);
    }
    const choice = completion.choices[0];
    if (!choice) throw new AiError("BAD_REQUEST", "openai returned no choices");
    const toolCalls: ToolCall[] = [];
    for (const c of choice.message.tool_calls ?? []) {
      if (c.type !== "function") continue;
      toolCalls.push({
        id: c.id,
        name: c.function.name,
        input: parseArgs(c.function.arguments),
      });
    }
    const usage = completion.usage;
    const cached = usage?.prompt_tokens_details?.cached_tokens ?? 0;
    return {
      text: choice.message.content ?? "",
      toolCalls,
      stopReason: choice.message.refusal
        ? "refusal"
        : stopReason(choice.finish_reason),
      usage: {
        inputTokens: Math.max(0, (usage?.prompt_tokens ?? 0) - cached),
        outputTokens: usage?.completion_tokens ?? 0,
        cacheReadTokens: cached,
        cacheWriteTokens: usage?.prompt_tokens_details?.cache_write_tokens ?? 0,
      },
      model: completion.model,
    };
  }
}

function toMessages(
  messages: ChatMessage[],
): OpenAI.Chat.Completions.ChatCompletionMessageParam[] {
  return messages.map(
    (m): OpenAI.Chat.Completions.ChatCompletionMessageParam => {
      if (m.role === "user") return { role: "user", content: m.content };
      if (m.role === "assistant") {
        return {
          role: "assistant",
          content: m.content || null,
          ...(m.toolCalls?.length
            ? {
                tool_calls: m.toolCalls.map((c) => ({
                  id: c.id,
                  type: "function" as const,
                  function: {
                    name: c.name,
                    arguments: JSON.stringify(c.input),
                  },
                })),
              }
            : {}),
        };
      }
      return { role: "tool", tool_call_id: m.toolCallId, content: m.content };
    },
  );
}

/** Tool arguments arrive as a JSON string; invalid JSON is passed on as a string and rejected by validation. */
function parseArgs(text: string): unknown {
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return text;
  }
}

function stopReason(r: string | null | undefined): StopReason {
  switch (r) {
    case "stop":
      return "end";
    case "length":
      return "max_tokens";
    case "tool_calls":
    case "function_call":
      return "tool_use";
    case "content_filter":
      return "refusal";
    default:
      return "other";
  }
}

function translate(err: unknown, signal: AbortSignal): AiError {
  if (err instanceof APIUserAbortError || isAbort(err, signal))
    return new AiError("CANCELLED", "request cancelled");
  if (err instanceof APIConnectionTimeoutError)
    return new AiError("TIMEOUT", "openai timed out");
  if (err instanceof APIError) {
    return fromStatus(
      err.status,
      "openai",
      retryAfterMs(err.headers?.get("retry-after")),
    );
  }
  return new AiError("NETWORK", "openai unreachable");
}
