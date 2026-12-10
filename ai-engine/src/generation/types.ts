/**
 * Shapes of the generation context (GET /internal/v1/generation/jobs/{id}/context) and of submitted drafts
 * (contract: test-generation.schema.json GenerationContext / TestCaseDraft). Plain arrays instead of the generated
 * bounded tuple types: the backend validates every draft against the contract and the project's evidence.
 */

export type Basis = "OBSERVED" | "DOCUMENTED" | "INFERRED" | "UNKNOWN";

export interface ContextModule {
  id: string;
  name: string;
  path?: string;
  parentId?: string;
}

export interface ContextPage {
  id: string;
  moduleId?: string;
  routeKey: string;
  title: string;
  headings: string[];
  breadcrumbs: string[];
  access: Array<{ role: string; access: string; httpStatus?: number }>;
}

export interface ContextElement {
  id: string;
  pageId: string;
  kind: string;
  role?: string;
  name: string;
  locator: string;
  attributes?: Record<string, unknown>;
  revealedBy?: string;
  safety?: string;
}

export interface ContextEndpoint {
  id: string;
  method: string;
  route: string;
  statuses: unknown;
  contentType?: string;
  responseShape?: unknown;
  blocked: boolean;
  pageIds?: string[];
}

export interface ContextRequirement {
  id: string;
  key: string;
  kind: string;
  title: string;
  body?: string;
  status: string;
  moduleId?: string;
  parentId?: string;
  externalRef?: string;
}

export interface ContextTestCase {
  id: string;
  key: string;
  moduleId?: string;
  title: string;
  category?: string;
  subcategory?: string;
  status: string;
}

export interface GenerationRequest {
  sources?: Record<string, unknown>;
  moduleIds?: string[];
  categories?: string[];
  scenarioTypes?: string[];
  agents?: string[];
  useAi?: boolean;
  maxCases?: number;
  provider?: string;
  model?: string;
}

export interface GenerationContext {
  jobId: string;
  request: GenerationRequest;
  maxCases: number;
  modules: ContextModule[];
  pages: ContextPage[];
  elements: ContextElement[];
  endpoints: ContextEndpoint[];
  requirements: ContextRequirement[];
  testCases: ContextTestCase[];
  truncated: boolean;
}

export interface DraftContent {
  title: string;
  description?: string;
  intent?: string;
  category: string;
  subcategory: string;
  priority: string;
  severity: string;
  tags: string[];
  preconditions: string[];
  testData: Array<{ name: string; description: string; sensitive?: boolean }>;
  steps: Array<{ action: string; expected?: string; basis?: Basis }>;
  expectedResults: Array<{ text: string; basis: Basis }>;
  evidenceRefs: Array<{ kind: string; id: string }>;
  requiredRole?: string;
  environmentRestrictions: string[];
  mutationRisk: "NONE" | "LOW" | "HIGH" | "DESTRUCTIVE";
  automationFeasibility: "AUTOMATABLE" | "PARTIAL" | "MANUAL_ONLY";
  confidence: "HIGH" | "MEDIUM" | "LOW";
  dependencies: string[];
  assumptions: string[];
}

export interface Draft {
  moduleId?: string;
  agent: string;
  content: DraftContent;
}

export interface Totals {
  created: number;
  updated: number;
  unchanged: number;
  duplicate: number;
  proposed: number;
  invalid: number;
}

export const ZERO_TOTALS: Totals = Object.freeze({
  created: 0,
  updated: 0,
  unchanged: 0,
  duplicate: 0,
  proposed: 0,
  invalid: 0,
});

export function addTotals(a: Totals, b: Partial<Totals>): Totals {
  return {
    created: a.created + (b.created ?? 0),
    updated: a.updated + (b.updated ?? 0),
    unchanged: a.unchanged + (b.unchanged ?? 0),
    duplicate: a.duplicate + (b.duplicate ?? 0),
    proposed: a.proposed + (b.proposed ?? 0),
    invalid: a.invalid + (b.invalid ?? 0),
  };
}
