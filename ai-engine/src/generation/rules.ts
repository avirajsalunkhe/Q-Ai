import type {
  ContextElement,
  ContextPage,
  ContextRequirement,
  Draft,
  DraftContent,
  GenerationContext,
} from "./types.js";

/**
 * Deterministic test design from evidence (no AI). Every rule turns one observed fact (a rendered page, a required
 * or bounded input, role access, a session redirect, a successful GET endpoint, a revealed panel) or one approved
 * requirement (acceptance criterion, OpenAPI operation) into a templated draft that cites it. The same evidence
 * always yields byte-identical drafts, so repeated runs are recognised as unchanged by the backend. Behaviour the
 * evidence does not show is marked INFERRED and listed as an assumption, never asserted.
 */

export const RULES_AGENT = "evidence-rules";
const NON_PRODUCTION = "non-production";

export interface RulesResult {
  drafts: Draft[];
  gaps: string[];
}

const byKey =
  <T>(key: (t: T) => string) =>
  (a: T, b: T): number =>
    key(a) < key(b) ? -1 : key(a) > key(b) ? 1 : 0;

function base(
  title: string,
  category: string,
  subcategory: string,
  refs: Array<{ kind: string; id: string }>,
): DraftContent {
  return {
    title: title.slice(0, 300),
    category,
    subcategory,
    priority: "P2",
    severity: "MINOR",
    tags: ["evidence-rules"],
    preconditions: [],
    testData: [],
    steps: [],
    expectedResults: [],
    evidenceRefs: refs,
    environmentRestrictions: [],
    mutationRisk: "NONE",
    automationFeasibility: "AUTOMATABLE",
    confidence: "HIGH",
    dependencies: [],
    assumptions: [],
  };
}

const q = (s: string): string =>
  `"${s.replace(/\s+/g, " ").trim().slice(0, 120)}"`;

function pageName(p: ContextPage): string {
  return p.title.trim() || p.headings[0]?.trim() || p.routeKey;
}

function attr(e: ContextElement, name: string): string | undefined {
  const v = e.attributes?.[name];
  if (v === undefined || v === null || v === false) return undefined;
  return v === true ? "" : String(v);
}

function visibleRole(p: ContextPage): string | undefined {
  return p.access.find((a) => a.access === "VISIBLE")?.role;
}

function roleOf(role: string | undefined): string | undefined {
  return role && role !== "anonymous" ? role : undefined;
}

// --- rules -----------------------------------------------------------------------------------------------------

function pageRenders(p: ContextPage): Draft | undefined {
  const role = visibleRole(p);
  if (!role && p.access.length) return undefined;
  if (!p.title.trim() && !p.headings.length) return undefined;
  const c = base(
    `${pageName(p)} page renders its title and headings`,
    "UI",
    "POSITIVE",
    [{ kind: "PAGE", id: p.id }],
  );
  c.intent = `render ${p.routeKey}`;
  c.requiredRole = roleOf(role);
  c.steps.push({
    action: `Open the page ${p.routeKey}${roleOf(role) ? ` as ${role}` : ""}`,
  });
  if (p.title.trim())
    c.expectedResults.push({
      text: `The document title is ${q(p.title)}`,
      basis: "OBSERVED",
    });
  for (const h of p.headings.slice(0, 3))
    c.expectedResults.push({
      text: `The heading ${q(h)} is visible`,
      basis: "OBSERVED",
    });
  if (!c.expectedResults.length) return undefined;
  c.tags.push("smoke");
  return { moduleId: p.moduleId, agent: RULES_AGENT, content: c };
}

const FIELDS = new Set(["INPUT", "TEXTAREA", "SELECT"]);

function requiredField(e: ContextElement, p: ContextPage): Draft | undefined {
  if (!FIELDS.has(e.kind) || !e.name.trim()) return undefined;
  if (attr(e, "required") === undefined && attr(e, "aria-required") !== "true")
    return undefined;
  const c = base(
    `${e.name} is required on ${pageName(p)}`,
    "NEGATIVE",
    "VALIDATION",
    [
      { kind: "UI_ELEMENT", id: e.id },
      { kind: "PAGE", id: p.id },
    ],
  );
  c.intent = `required ${e.name}`;
  c.priority = "P1";
  c.severity = "MAJOR";
  c.requiredRole = roleOf(visibleRole(p));
  c.preconditions.push(`The page ${p.routeKey} is open`);
  c.steps.push({ action: `Leave ${q(e.name)} empty` });
  c.steps.push({
    action: "Try to submit the form",
    expected: "The form is not submitted and the field is reported as required",
    basis: "INFERRED",
  });
  c.expectedResults.push({
    text: `${q(e.name)} is marked as required`,
    basis: "OBSERVED",
  });
  c.expectedResults.push({
    text: "Submission is prevented and a validation message is shown",
    basis: "INFERRED",
  });
  c.assumptions.push(
    "The validation message and blocked submission are inferred from the required attribute; they were not observed.",
  );
  c.mutationRisk = "LOW";
  c.environmentRestrictions.push(NON_PRODUCTION);
  c.confidence = "MEDIUM";
  return { moduleId: p.moduleId, agent: RULES_AGENT, content: c };
}

function boundaryField(e: ContextElement, p: ContextPage): Draft | undefined {
  if (!FIELDS.has(e.kind) || !e.name.trim()) return undefined;
  const limits: string[] = [];
  const maxLen = attr(e, "maxlength");
  const minLen = attr(e, "minlength");
  const min = attr(e, "min");
  const max = attr(e, "max");
  const pattern = attr(e, "pattern");
  if (maxLen) limits.push(`at most ${maxLen} characters`);
  if (minLen) limits.push(`at least ${minLen} characters`);
  if (min) limits.push(`a minimum of ${min}`);
  if (max) limits.push(`a maximum of ${max}`);
  if (pattern) limits.push(`the pattern ${q(pattern)}`);
  if (!limits.length) return undefined;
  const c = base(
    `${e.name} boundaries on ${pageName(p)}`,
    "BOUNDARY",
    "BOUNDARY_VALUE",
    [
      { kind: "UI_ELEMENT", id: e.id },
      { kind: "PAGE", id: p.id },
    ],
  );
  c.intent = `boundaries ${e.name}`;
  c.requiredRole = roleOf(visibleRole(p));
  c.preconditions.push(`The page ${p.routeKey} is open`);
  if (maxLen)
    c.steps.push({
      action: `Type ${Number(maxLen) + 1} characters into ${q(e.name)}`,
      expected: `The field keeps at most ${maxLen} characters`,
      basis: "INFERRED",
    });
  if (minLen)
    c.steps.push({
      action: `Type ${Math.max(0, Number(minLen) - 1)} characters into ${q(e.name)} and leave the field`,
      expected: "The value is reported as too short",
      basis: "INFERRED",
    });
  if (min)
    c.steps.push({
      action: `Enter a value below ${min} into ${q(e.name)}`,
      expected: "The value is reported as out of range",
      basis: "INFERRED",
    });
  if (max)
    c.steps.push({
      action: `Enter a value above ${max} into ${q(e.name)}`,
      expected: "The value is reported as out of range",
      basis: "INFERRED",
    });
  if (pattern)
    c.steps.push({
      action: `Enter a value that does not match the pattern into ${q(e.name)}`,
      expected: "The value is reported as invalid",
      basis: "INFERRED",
    });
  c.expectedResults.push({
    text: `${q(e.name)} declares ${limits.join(", ")}`,
    basis: "OBSERVED",
  });
  c.expectedResults.push({
    text: "Values outside the declared limits are rejected or trimmed",
    basis: "INFERRED",
  });
  c.assumptions.push(
    "How the application reacts at the limits is inferred from the input's declared constraints.",
  );
  c.confidence = "MEDIUM";
  return { moduleId: p.moduleId, agent: RULES_AGENT, content: c };
}

function revealed(
  e: ContextElement,
  p: ContextPage,
  all: Map<string, ContextElement>,
): Draft | undefined {
  if (!e.revealedBy || !e.name.trim()) return undefined;
  const control = [...all.values()].find(
    (o) => o.pageId === e.pageId && o.locator === e.revealedBy,
  );
  const c = base(
    `${control?.name?.trim() || "A control"} reveals ${e.name} on ${pageName(p)}`,
    "FUNCTIONAL",
    "POSITIVE",
    [
      { kind: "UI_ELEMENT", id: e.id },
      ...(control ? [{ kind: "UI_ELEMENT", id: control.id }] : []),
      { kind: "PAGE", id: p.id },
    ],
  );
  c.intent = `reveal ${e.name}`;
  c.requiredRole = roleOf(visibleRole(p));
  c.preconditions.push(`The page ${p.routeKey} is open`);
  c.steps.push({
    action: `Activate ${control ? q(control.name) : "the control that reveals it"}`,
    expected: `${q(e.name)} becomes visible`,
    basis: "OBSERVED",
  });
  c.expectedResults.push({
    text: `${q(e.name)} (${e.kind.toLowerCase()}) is visible`,
    basis: "OBSERVED",
  });
  return { moduleId: p.moduleId, agent: RULES_AGENT, content: c };
}

function permission(p: ContextPage): Draft[] {
  const out: Draft[] = [];
  const allowed = p.access
    .filter((a) => a.access === "VISIBLE")
    .map((a) => a.role);
  for (const a of [...p.access].sort(byKey((x) => x.role))) {
    if (a.access === "DENIED" || a.httpStatus === 403) {
      const c = base(
        `${a.role} cannot open ${pageName(p)}`,
        "SECURITY",
        "PERMISSION",
        [{ kind: "PAGE", id: p.id }],
      );
      c.intent = `deny ${a.role} ${p.routeKey}`;
      c.priority = "P1";
      c.severity = "CRITICAL";
      c.requiredRole = roleOf(a.role);
      c.preconditions.push(`Signed in as ${a.role}`);
      c.steps.push({
        action: `Open the page ${p.routeKey}`,
        expected: `Access is denied${a.httpStatus ? ` (HTTP ${a.httpStatus})` : ""}`,
        basis: "OBSERVED",
      });
      c.expectedResults.push({
        text: `The content of ${q(pageName(p))} is not shown to ${a.role}`,
        basis: "OBSERVED",
      });
      if (allowed.length)
        c.assumptions.push(`The page is visible to: ${allowed.join(", ")}.`);
      out.push({ moduleId: p.moduleId, agent: RULES_AGENT, content: c });
    } else if (a.access === "LOGIN_REDIRECT") {
      const c = base(
        `${pageName(p)} requires a session`,
        "SECURITY",
        "SESSION",
        [{ kind: "PAGE", id: p.id }],
      );
      c.intent = `session ${p.routeKey}`;
      c.priority = "P1";
      c.severity = "CRITICAL";
      c.preconditions.push(
        a.role === "anonymous"
          ? "No user is signed in"
          : `Signed in as ${a.role} with an expired session`,
      );
      c.steps.push({
        action: `Open the page ${p.routeKey}`,
        expected: "The browser is redirected to sign in",
        basis: "OBSERVED",
      });
      c.expectedResults.push({
        text: `The content of ${q(pageName(p))} is not shown without a session`,
        basis: "OBSERVED",
      });
      out.push({ moduleId: p.moduleId, agent: RULES_AGENT, content: c });
    }
  }
  return out;
}

function statusList(v: unknown): number[] {
  return Array.isArray(v)
    ? v.filter((s): s is number => Number.isInteger(s)).sort((a, b) => a - b)
    : [];
}

function endpoint(
  ep: GenerationContext["endpoints"][number],
  pages: Map<string, ContextPage>,
): Draft | undefined {
  if (ep.blocked || ep.method !== "GET") return undefined;
  const ok = statusList(ep.statuses).filter((s) => s >= 200 && s < 300);
  if (!ok.length) return undefined;
  const page = (ep.pageIds ?? [])
    .map((id) => pages.get(id))
    .filter((p): p is ContextPage => !!p)
    .sort(byKey((p) => p.routeKey))[0];
  const c = base(`GET ${ep.route} responds successfully`, "API", "POSITIVE", [
    { kind: "API_ENDPOINT", id: ep.id },
    ...(page ? [{ kind: "PAGE", id: page.id }] : []),
  ]);
  c.intent = `get ${ep.route}`;
  c.requiredRole = page ? roleOf(visibleRole(page)) : undefined;
  c.steps.push({
    action: `Send GET ${ep.route} with the parameters the application used`,
    expected: `The status is ${ok.join(" or ")}`,
    basis: "OBSERVED",
  });
  c.expectedResults.push({
    text: `The response status is ${ok.join(" or ")}`,
    basis: "OBSERVED",
  });
  if (ep.contentType)
    c.expectedResults.push({
      text: `The content type is ${ep.contentType}`,
      basis: "OBSERVED",
    });
  if (
    ep.responseShape &&
    typeof ep.responseShape === "object" &&
    !Array.isArray(ep.responseShape)
  ) {
    const fields = Object.keys(ep.responseShape).sort().slice(0, 12);
    if (fields.length)
      c.expectedResults.push({
        text: `The response contains the fields ${fields.join(", ")}`,
        basis: "OBSERVED",
      });
  }
  return { moduleId: page?.moduleId, agent: RULES_AGENT, content: c };
}

const GHERKIN = /^\s*(given|when|then|and|but)\b\s*(.*)$/i;
const NEGATIVE =
  /\b(invalid|error|declin\w*|fail\w*|reject\w*|denied|not|cannot|without)\b/i;

/**
 * Splits one-line criteria ("Given a cart When I pay Then …", "Given a cart, when I pay, then …") into one clause
 * per keyword. Only lines that start with a keyword are split, at a capitalised keyword or a keyword after a
 * comma, so ordinary prose ("pay and confirm") stays intact.
 */
const CLAUSE_BREAK =
  /\s+(?=(?:When|Then|And|But)\b)|,\s*(?=(?:[Ww]hen|[Tt]hen|[Aa]nd|[Bb]ut)\b)/;

function gherkinClauses(line: string): string[] {
  if (!GHERKIN.test(line)) return [line];
  return line
    .split(CLAUSE_BREAK)
    .map((l) => l.trim())
    .filter(Boolean);
}

function acceptanceCriterion(r: ContextRequirement): Draft | undefined {
  const lines = (r.body ?? r.title)
    .split(/\r?\n/)
    .flatMap((l) => gherkinClauses(l.trim()))
    .filter(Boolean);
  const given: string[] = [];
  const when: string[] = [];
  const then: string[] = [];
  let section: string[] | undefined;
  for (const line of lines) {
    const m = GHERKIN.exec(line);
    if (!m) continue;
    const word = m[1]!.toLowerCase();
    if (word === "given") section = given;
    else if (word === "when") section = when;
    else if (word === "then") section = then;
    section?.push(m[2]!.trim());
  }
  if (!when.length || !then.length) return undefined;
  const title = r.title.replace(/^(scenario( outline)?:\s*)/i, "").trim();
  const c = base(
    `${r.key} ${title}`,
    "FUNCTIONAL",
    NEGATIVE.test(r.title + " " + then.join(" ")) ? "NEGATIVE" : "POSITIVE",
    [{ kind: "REQUIREMENT", id: r.id }],
  );
  c.intent = `ac ${r.key}`;
  c.priority = "P1";
  c.severity = "MAJOR";
  c.preconditions.push(...given);
  when.forEach((w, i) =>
    c.steps.push(
      i === when.length - 1
        ? { action: w, expected: then[0], basis: "DOCUMENTED" }
        : { action: w },
    ),
  );
  for (const t of then)
    c.expectedResults.push({ text: t, basis: "DOCUMENTED" });
  c.tags.push("acceptance");
  c.automationFeasibility = "PARTIAL";
  c.assumptions.push(
    "Locators and test data are not documented; map the steps to the application before automating.",
  );
  return { moduleId: r.moduleId, agent: RULES_AGENT, content: c };
}

function apiOperation(r: ContextRequirement): Draft | undefined {
  const m = /^(GET|PUT|POST|DELETE|PATCH|HEAD|OPTIONS)\s+(\S+)/.exec(r.title);
  if (!m) return undefined;
  const method = m[1]!;
  const path = m[2]!;
  const codes =
    /Responses:\s*(.*)$/m
      .exec(r.body ?? "")?.[1]
      ?.split(";")
      .map((s) => s.trim().split(/\s+/)[0] ?? "")
      .filter((s) => /^[1-5]\d\d$|^default$/.test(s)) ?? [];
  const c = base(
    `${method} ${path} responds as documented`,
    "API",
    "POSITIVE",
    [{ kind: "REQUIREMENT", id: r.id }],
  );
  c.intent = `api ${method} ${path}`;
  c.steps.push({
    action: `Send ${method} ${path} with valid ${/Request body/.test(r.body ?? "") ? "parameters and body" : "parameters"}`,
  });
  if (codes.length)
    c.expectedResults.push({
      text: `The response status is one of the documented statuses ${codes.join(", ")}`,
      basis: "DOCUMENTED",
    });
  else
    c.expectedResults.push({
      text: "The response matches the documented operation",
      basis: "INFERRED",
    });
  const success = codes.find((s) => s.startsWith("2"));
  if (success)
    c.steps[0] = {
      ...c.steps[0]!,
      expected: `The status is ${success}`,
      basis: "DOCUMENTED",
    };
  if (method !== "GET" && method !== "HEAD" && method !== "OPTIONS") {
    c.mutationRisk = method === "DELETE" ? "DESTRUCTIVE" : "HIGH";
    c.environmentRestrictions.push(NON_PRODUCTION);
  }
  c.automationFeasibility = "PARTIAL";
  c.assumptions.push(
    "Valid parameter values are not documented; choose test data before automating.",
  );
  return { moduleId: r.moduleId, agent: RULES_AGENT, content: c };
}

/** All rule drafts for the context, in a stable order, plus coverage gaps that need a human or an AI agent. */
export function evidenceDrafts(ctx: GenerationContext): RulesResult {
  const drafts: Draft[] = [];
  const gaps: string[] = [];
  const pages = new Map(ctx.pages.map((p) => [p.id, p]));
  const elements = new Map(ctx.elements.map((e) => [e.id, e]));
  for (const p of [...ctx.pages].sort(
    byKey((x) => x.routeKey + "\u0000" + x.id),
  )) {
    const d = pageRenders(p);
    if (d) drafts.push(d);
    drafts.push(...permission(p));
  }
  for (const e of [...ctx.elements].sort(
    byKey((x) => x.pageId + "\u0000" + x.name + "\u0000" + x.id),
  )) {
    const p = pages.get(e.pageId);
    if (!p) continue;
    for (const rule of [requiredField, boundaryField]) {
      const d = rule(e, p);
      if (d) drafts.push(d);
    }
    const r = revealed(e, p, elements);
    if (r) drafts.push(r);
  }
  for (const ep of [...ctx.endpoints].sort(
    byKey((x) => x.route + "\u0000" + x.method + "\u0000" + x.id),
  )) {
    const d = endpoint(ep, pages);
    if (d) drafts.push(d);
  }
  const reqs = [...ctx.requirements].sort(
    byKey((r) => r.key.padStart(12, "0")),
  );
  const withCriteria = new Set(
    reqs
      .filter((r) => r.kind === "ACCEPTANCE_CRITERION" && r.parentId)
      .map((r) => r.parentId!),
  );
  for (const r of reqs) {
    if (r.kind === "ACCEPTANCE_CRITERION") {
      const d = acceptanceCriterion(r);
      if (d) drafts.push(d);
      else
        gaps.push(
          `${r.key}: acceptance criterion without Given/When/Then steps needs a manually designed case`,
        );
    } else if (r.kind === "API_OPERATION") {
      const d = apiOperation(r);
      if (d) drafts.push(d);
    } else if (r.kind === "USER_STORY" && !withCriteria.has(r.id)) {
      gaps.push(
        `${r.key}: user story without acceptance criteria; outcomes cannot be asserted from it`,
      );
    } else if (r.kind === "BUSINESS_RULE") {
      gaps.push(
        `${r.key}: business rule needs a case designed by an agent or a person (no observable steps)`,
      );
    } else if (r.kind === "REQUIREMENT") {
      gaps.push(`${r.key}: requirement without testable steps`);
    }
  }
  if (ctx.truncated)
    gaps.push(
      "The evidence pack was truncated; narrow the generation to modules for complete coverage",
    );
  return { drafts, gaps: gaps.slice(0, 30) };
}

/** Keeps the drafts the request asked for (categories, scenario types), at most max of them. */
export function selectDrafts(
  drafts: Draft[],
  req: GenerationContext["request"],
  max: number,
): Draft[] {
  const cats = req.categories?.length ? new Set(req.categories) : undefined;
  const scen = req.scenarioTypes?.length
    ? new Set(req.scenarioTypes)
    : undefined;
  return drafts
    .filter(
      (d) =>
        (!cats || cats.has(d.content.category)) &&
        (!scen || scen.has(d.content.subcategory)),
    )
    .slice(0, Math.max(0, max));
}
