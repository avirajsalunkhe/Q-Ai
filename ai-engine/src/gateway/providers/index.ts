import type { AdapterFactory } from "../types.js";
import { AnthropicAdapter } from "./anthropic.js";
import { GeminiAdapter } from "./gemini.js";
import { OpenAiAdapter } from "./openai.js";

/** Creates the adapter for a provider's wire protocol. New providers are added here, not in agent code. */
export const defaultAdapterFactory: AdapterFactory = (adapter, apiKey) => {
  switch (adapter) {
    case "ANTHROPIC":
      return new AnthropicAdapter(apiKey);
    case "OPENAI":
      return new OpenAiAdapter(apiKey);
    case "GEMINI":
      return new GeminiAdapter(apiKey);
  }
};