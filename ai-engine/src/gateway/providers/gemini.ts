import {
  ApiError,
  FinishReason,
  GoogleGenAI,
  type Content,
  type GenerateContentResponse,
  type Part,
} from "@google/genai";
import { AiError, fromStatus, isAbort } from "../errors.js";
import type {
  ChatMessage,
  ProviderAdapter,
  ProviderRequest,
  ProviderResponse,
  StopReason,
  ToolCall,
} from "../types.js";

/**
 * Google Gemini (Developer API) through the official SDK, with JSON-schema output and function declarations.
 * SDK retries are off (attempts: 1). Thought parts are dropped from the visible answer and only replayed unchanged
 * (with their signatures) inside the same tool loop.
 */
export class GeminiAdapter implements ProviderAdapter {
  readonly adapter = "GEMINI" as const;
  private readonly client: GoogleGenAI;

  constructor(apiKey: string, client?: GoogleGenAI) {
    this.client =
      client ??
      new GoogleGenAI({
        apiKey,
        httpOptions: { retryOptions: { attempts: 1 } },
      });
  }

  async send(req: ProviderRequest): Promise<ProviderResponse> {
    let res: GenerateContentResponse;
    try {
      res = await this.client.models.generateContent({
        model: req.model,
        contents: toContents(req.messages),
        config: {
          systemInstruction: req.system,
          maxOutputTokens: req.maxOutputTokens,
          abortSignal: req.signal,
          httpOptions: { timeout: req.timeoutMs },
          ...(req.outputSchema && !req.tools?.length
            ? {
                responseMimeType: "application/json",
                responseJsonSchema: req.outputSchema.schema,
              }
            : {}),
          ...(req.tools?.length
            ? {
                tools: [
                  {
                    functionDeclarations: req.tools.map((t) => ({
                      name: t.name,
                      description: t.description,
                      parametersJsonSchema: t.inputSchema,
                    })),
                  },
                ],
              }
            : {}),
        },
      });
    } catch (err) {
      throw translate(err, req.signal);
    }
    const candidate = res.candidates?.[0];
    const parts: Part[] = candidate?.content?.parts ?? [];
    const text: string[] = [];
    const toolCalls: ToolCall[] = [];
    parts.forEach((p, i) => {
      if (p.thought) return;
      if (typeof p.text === "string") text.push(p.text);
      if (p.functionCall?.name) {
        toolCalls.push({
          id: p.functionCall.id ?? `call-${i}`,
          name: p.functionCall.name,
          input: p.functionCall.args ?? {},
        });
      }
    });
    const usage = res.usageMetadata;
    const cached = usage?.cachedContentTokenCount ?? 0;
    return {
      text: text.join(""),
      toolCalls,
      stopReason:
        toolCalls.length > 0
          ? "tool_use"
          : stopReason(candidate?.finishReason, res),
      usage: {
        inputTokens: Math.max(0, (usage?.promptTokenCount ?? 0) - cached),
        // Thinking tokens are billed as output.
        outputTokens:
          (usage?.candidatesTokenCount ?? 0) + (usage?.thoughtsTokenCount ?? 0),
        cacheReadTokens: cached,
        cacheWriteTokens: 0,
      },
      model: res.modelVersion ?? req.model,
      ...(toolCalls.length
        ? { providerContent: { adapter: "GEMINI" as const, blocks: parts } }
        : {}),
    };
  }
}

function toContents(messages: ChatMessage[]): Content[] {
  const out: Content[] = [];
  for (const m of messages) {
    if (m.role === "user") {
      out.push({ role: "user", parts: [{ text: m.content }] });
    } else if (m.role === "assistant") {
      if (m.providerContent?.adapter === "GEMINI") {
        out.push({ role: "model", parts: m.providerContent.blocks as Part[] });
        continue;
      }
      const parts: Part[] = [];
      if (m.content) parts.push({ text: m.content });
      for (const c of m.toolCalls ?? [])
        parts.push({
          functionCall: {
            id: c.id,
            name: c.name,
            args: (c.input ?? {}) as Record<string, unknown>,
          },
        });
      out.push({ role: "model", parts });
    } else {
      const part: Part = {
        functionResponse: {
          id: m.toolCallId,
          name: m.name,
          response: m.isError ? { error: m.content } : { output: m.content },
        },
      };
      const last = out.at(-1);
      if (
        last?.role === "user" &&
        last.parts?.every((p) => p.functionResponse)
      ) {
        last.parts.push(part);
      } else {
        out.push({ role: "user", parts: [part] });
      }
    }
  }
  return out;
}

function stopReason(
  r: FinishReason | undefined,
  res: GenerateContentResponse,
): StopReason {
  if (res.promptFeedback?.blockReason) return "refusal";
  switch (r) {
    case FinishReason.STOP:
      return "end";
    case FinishReason.MAX_TOKENS:
      return "max_tokens";
    case FinishReason.SAFETY:
    case FinishReason.PROHIBITED_CONTENT:
    case FinishReason.BLOCKLIST:
    case FinishReason.SPII:
    case FinishReason.RECITATION:
      return "refusal";
    default:
      return "other";
  }
}

function translate(err: unknown, signal: AbortSignal): AiError {
  if (isAbort(err, signal))
    return new AiError("CANCELLED", "request cancelled");
  if (err instanceof ApiError) return fromStatus(err.status, "gemini");
  if (err instanceof Error && /timed? ?out/i.test(err.message))
    return new AiError("TIMEOUT", "gemini timed out");
  return new AiError("NETWORK", "gemini unreachable");
}
