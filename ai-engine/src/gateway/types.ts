/** Provider-independent request/response shapes of the AI gateway. */

export type Adapter = "ANTHROPIC" | "OPENAI" | "GEMINI";
export type Tier = "FAST" | "BALANCED" | "DEEP";

export interface ModelConfig {
  modelId: string;
  tier: Tier;
  maxOutputTokens: number;
  contextWindowTokens: number;
}

export interface ProviderConfig {
  providerKey: string;
  adapter: Adapter;
  credentialId: string;
  maxConcurrency: number;
  requestsPerMinute: number;
  requestTimeoutMs: number;
  models: ModelConfig[];
}

/** A tool the model may call. Execution is done by the engine after a permission check, never by the provider. */
export interface ToolSpec {
  name: string;
  description: string;
  /** JSON Schema of the input (already provider-compatible: closed objects, all properties required). */
  inputSchema: Record<string, unknown>;
}

export interface ToolCall {
  id: string;
  name: string;
  input: unknown;
}

export type ChatMessage =
  | { role: "user"; content: string }
  | {
      role: "assistant";
      content: string;
      toolCalls?: ToolCall[];
      /**
       * The provider's own content blocks for this turn, replayed unchanged to the same adapter (required by some
       * providers between tool calls). In memory only: never logged or persisted.
       */
      providerContent?: { adapter: Adapter; blocks: unknown };
    }
  | {
      role: "tool";
      toolCallId: string;
      name: string;
      content: string;
      isError?: boolean;
    };

export interface ProviderRequest {
  model: string;
  system: string;
  messages: ChatMessage[];
  maxOutputTokens: number;
  /** Structured output: the final answer must be JSON matching this (provider-compatible) schema. */
  outputSchema?: { name: string; schema: Record<string, unknown> };
  tools?: ToolSpec[];
  /** Stable cache hint (providers that support prompt caching cache the system prompt and tools). */
  cacheSystemPrompt?: boolean;
  timeoutMs: number;
  signal: AbortSignal;
}

export interface Usage {
  /** Uncached input tokens. */
  inputTokens: number;
  outputTokens: number;
  cacheReadTokens: number;
  cacheWriteTokens: number;
}

export type StopReason =
  "end" | "max_tokens" | "tool_use" | "refusal" | "other";

export interface ProviderResponse {
  /** Visible answer text only (model reasoning is never surfaced or stored). */
  text: string;
  toolCalls: ToolCall[];
  stopReason: StopReason;
  usage: Usage;
  model: string;
  /** Provider content blocks to replay in the next turn of a tool loop (see ChatMessage). */
  providerContent?: { adapter: Adapter; blocks: unknown };
}

/** One provider wire protocol. Adapters translate errors into the AiError taxonomy (errors.ts). */
export interface ProviderAdapter {
  readonly adapter: Adapter;
  send(req: ProviderRequest): Promise<ProviderResponse>;
}

export type AdapterFactory = (
  adapter: Adapter,
  apiKey: string,
) => ProviderAdapter;

export const EMPTY_USAGE: Usage = Object.freeze({
  inputTokens: 0,
  outputTokens: 0,
  cacheReadTokens: 0,
  cacheWriteTokens: 0,
});
