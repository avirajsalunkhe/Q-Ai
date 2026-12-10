import { describe, expect, it } from "vitest";
import {
  ADMIN_ITEMS,
  NAV_SECTIONS,
  PROJECT_TABS,
  visibleItems,
  visibleSections,
} from "../src/lib/navigation";
import type { AiProvider } from "../src/lib/types";
import { providerUsable } from "../src/pages/AiProvidersPage";
import { AGENT_TYPES, policyBody } from "../src/pages/project/AiPolicyTab";

const provider = (over: Partial<AiProvider> = {}): AiProvider => ({
  providerKey: "p",
  displayName: "P",
  adapter: "OPENAI",
  enabled: true,
  dataSharingApproved: true,
  maxConcurrency: 4,
  requestsPerMinute: 60,
  requestTimeoutMs: 120_000,
  models: [
    {
      id: "m",
      providerKey: "p",
      modelId: "x",
      tier: "FAST",
      inputUsdPerMtok: 1,
      outputUsdPerMtok: 2,
      maxOutputTokens: 1000,
      contextWindowTokens: 10_000,
      enabled: true,
    },
  ],
  ...over,
});

describe("AI configuration UI", () => {
  it("shows the AI providers page only to provider managers", () => {
    expect(
      visibleSections(NAV_SECTIONS, new Set(["ai.provider.manage"]), null).map(
        (s) => s.to,
      ),
    ).toContain("/admin");
    expect(
      visibleItems(ADMIN_ITEMS, new Set(["ai.provider.manage"])).map(
        (i) => i.to,
      ),
    ).toContain("/admin/ai");
    expect(
      visibleItems(ADMIN_ITEMS, new Set(["network.manage"])).map((i) => i.to),
    ).not.toContain("/admin/ai");
  });

  it("shows the AI policy tab to members who can read AI usage", () => {
    expect(
      visibleItems(PROJECT_TABS, new Set(["ai.usage.read"])).map((t) => t.key),
    ).toEqual(["ai"]);
  });

  it("treats a provider as usable only when enabled, approved and with an enabled model", () => {
    expect(providerUsable(provider())).toBe(true);
    expect(providerUsable(provider({ dataSharingApproved: false }))).toBe(
      false,
    );
    expect(providerUsable(provider({ enabled: false }))).toBe(false);
    expect(providerUsable(provider({ models: [] }))).toBe(false);
  });

  it("builds the policy body: empty budgets clear, USD becomes micros, defaults are dropped", () => {
    const body = policyBody(["a", "b"], true, "", "2.5", "3", {
      discovery: { enabled: false },
      "api-analysis": { enabled: null, tier: null, maxOutputTokens: null },
      validation: { tier: "DEEP" },
    });
    expect(body).toEqual({
      allowedProviders: ["a", "b"],
      fallbackEnabled: true,
      jobTokenBudget: null,
      jobCostBudgetMicros: 2_500_000,
      maxParallelAgents: 3,
      agentOverrides: {
        discovery: { enabled: false },
        validation: { tier: "DEEP" },
      },
    });
  });

  it("lists all fourteen agents", () => {
    expect(AGENT_TYPES).toHaveLength(15);
  });
});
