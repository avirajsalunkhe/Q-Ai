import Anthropic, {
  APIConnectionTimeoutError,
  APIError,
  APIUserAbortError,
} from "@anthropic-ai/sdk";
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
 * Anthropic Messages API through the official SDK. The request streams (long outputs never hit HTTP timeouts) and
 * the final message is assembled by the SDK. SDK retries are off: the gateway owns retries, backoff and fallback.
 * Thinking blocks are never surfaced; they are only replayed unchanged within the same tool loop.
 */
export class AnthropicAdapter implements ProviderAdapter {
  readonly adapter = "ANTHROPIC" as const;
  private readonly client: Anthropic;

  constructor(apiKey: string, client?: Anthropic) {
    this.client = client ?? new Anthropic({ apiKey, maxRetries: 0 });
  }

  async send(req: ProviderRequest): Promise<ProviderResponse> {
    const params: Anthropic.MessageCreateParamsNonStreaming = {
      model: req.model,
      max_tokens: req.maxOutputTokens,
      system: [
        {
          type: "text",
          text: req.system,
          ...(req.cacheSystemPrompt
            ? { cache_control: { type: "ephemeral" as const } }
            : {}),
        },
      ],
      messages: toMessages(req.messages),
      ...(req.tools?.length
        ? {
            tools: req.tools.map((t) => ({
              name: t.name,
              description: t.description,
              input_schema: t.inputSchema as Anthropic.Tool.InputSchema,
              strict: true,
            })),
            tool_choice: { type: "auto" as const },
          }
        : {}),
      ...(req.outputSchema
        ? {
            output_config: {
              format: {
                type: "json_schema" as const,
                schema: req.outputSchema.schema,
              },
            },
          }
        : {}),
    };
    let message: Anthropic.Message;
    try {
      message = await this.client.messages
        .stream(params, {
          signal: req.signal,
          timeout: req.timeoutMs,
          maxRetries: 0,
        })
        .finalMessage();
    } catch (err) {
      throw translate(err, req.signal);
    }
    const toolCalls: ToolCall[] = [];
    const text: string[] = [];
    for (const block of message.content) {
      if (block.type === "text") text.push(block.text);
      else if (block.type === "tool_use")
        toolCalls.push({ id: block.id, name: block.name, input: block.input });
    }
    return {
      text: text.join(""),
      toolCalls,
      stopReason: stopReason(message.stop_reason),
      usage: {
        inputTokens: message.usage.input_tokens,
        outputTokens: message.usage.output_tokens,
        cacheReadTokens: message.usage.cache_read_input_tokens ?? 0,
        cacheWriteTokens: message.usage.cache_creation_input_tokens ?? 0,
      },
      model: message.model,
      ...(toolCalls.length
        ? { providerContent: { adapter: "ANTHROPIC" as const, blocks: message.content } }
        : {}),
    };
  }
}

function toMessages(messages: ChatMessage[]): Anthropic.MessageParam[] {
  const out: Anthropic.MessageParam[] = [];
  for (const m of messages) {
    if (m.role === "user") {
      out.push({ role: "user", content: m.content });
    } else if (m.role === "assistant") {
      if (m.providerContent?.adapter === "ANTHROPIC") {
        out.push({
          role: "assistant",
          content: m.providerContent.blocks as Anthropic.ContentBlockParam[],
        });
        continue;
      }
      const blocks: Anthropic.ContentBlockParam[] = [];
      if (m.content) blocks.push({ type: "text", text: m.content });
      for (const c of m.toolCalls ?? [])
        blocks.push({
          type: "tool_use",
          id: c.id,
          name: c.name,
          input: c.input,
        });
      out.push({ role: "assistant", content: blocks });
    } else {
      const result: Anthropic.ToolResultBlockParam = {
        type: "tool_result",
        tool_use_id: m.toolCallId,
        content: m.content,
        ...(m.isError ? { is_error: true } : {}),
      };
      const last = out.at(-1);
      // All results of one assistant turn go back in a single user message.
      if (last?.role === "user" && Array.isArray(last.content)) {
        last.content.push(result);
      } else {
        out.push({ role: "user", content: [result] });
      }
    }
  }
  return out;
}

function stopReason(r: Anthropic.StopReason | null): StopReason {
  switch (r) {
    case "end_turn":
    case "stop_sequence":
      return "end";
    case "max_tokens":
    case "model_context_window_exceeded":
      return "max_tokens";
    case "tool_use":
      return "tool_use";
    case "refusal":
      return "refusal";
    default:
      return "other";
  }
}

function translate(err: unknown, signal: AbortSignal): AiError {
  if (err instanceof APIUserAbortError || isAbort(err, signal))
    return new AiError("CANCELLED", "request cancelled");
  if (err instanceof APIConnectionTimeoutError)
    return new AiError("TIMEOUT", "anthropic timed out");
  if (err instanceof APIError) {
    return fromStatus(
      err.status,
      "anthropic",
      retryAfterMs(err.headers?.get("retry-after")),
    );
  }
  return new AiError("NETWORK", "anthropic unreachable");
}
