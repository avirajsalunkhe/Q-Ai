/** Test repository (Phase 7): views of the backend's repository and script-run APIs, plus pure UI helpers. */

export type FileKind =
  "SPEC" | "FIXTURE" | "HELPER" | "TEST_DATA" | "CONFIG" | "MANIFEST" | "DOC";
export type FileSource = "GENERATED" | "MANUAL" | "ROLLBACK";
export type RunState =
  | "QUEUED"
  | "BUILDING"
  | "AUTHORING"
  | "PUBLISHING"
  | "PUBLISHED"
  | "NO_CHANGES"
  | "REJECTED"
  | "FAILED"
  | "CANCELLED";

export const ACTIVE_RUN_STATES: readonly RunState[] = [
  "QUEUED",
  "BUILDING",
  "AUTHORING",
  "PUBLISHING",
];

export interface RepositoryEntry {
  scriptId: string;
  path: string;
  kind: FileKind;
  category?: string;
  status: string;
  currentVersion: number;
  contentSha256: string;
  sizeBytes: number;
  source: FileSource;
  caseCount: number;
  updatedAt: string;
}

export interface RepositoryTree {
  publicationNumber: number;
  manifestSha256?: string;
  publishedAt?: string;
  files: RepositoryEntry[];
}

export interface MappedCase {
  testCaseId: string;
  key: string;
  title: string;
  status: string;
  testTitle?: string;
}

export interface ScriptVersion {
  versionNumber: number;
  contentSha256: string;
  sizeBytes: number;
  source: FileSource;
  publicationNumber?: number;
  runId?: string;
  createdBy?: string;
  createdAt: string;
}

export interface ScriptFile {
  entry: RepositoryEntry;
  content: string;
  cases: MappedCase[];
  versions: ScriptVersion[];
}

export interface ScriptComparison {
  scriptId: string;
  path: string;
  from: number;
  to: number;
  fromContent: string;
  toContent: string;
}

export interface Diagnostic {
  check: string;
  severity: "ERROR" | "WARNING";
  path?: string;
  line?: number;
  column?: number;
  rule?: string;
  caseId?: string;
  message: string;
}

export interface CheckResult {
  name: string;
  status: "PASSED" | "FAILED" | "SKIPPED";
  issues: number;
  durationMs?: number;
}

export interface RunTotals {
  cases: number;
  rendered: number;
  authored: number;
  rejected: number;
  unrendered: number;
  files: number;
  added: number;
  updated: number;
  unchanged: number;
  removed: number;
}

export interface ScriptRun {
  id: string;
  kind: "GENERATE" | "VALIDATE";
  state: RunState;
  attempt: number;
  input?: Record<string, unknown>;
  targetPath?: string;
  totals: RunTotals;
  checks: CheckResult[];
  diagnostics: Diagnostic[];
  publicationNumber?: number;
  jobId?: string;
  error?: string;
  createdAt: string;
  updatedAt: string;
  finishedAt?: string;
}

export interface RepositoryPublication {
  id: string;
  number: number;
  kind: "GENERATE" | "EDIT" | "ROLLBACK" | "RESTORE";
  state: "PREPARED" | "COMMITTED" | "ABORTED";
  runId?: string;
  rollbackOf?: number;
  added: number;
  updated: number;
  removed: number;
  fileCount: number;
  manifestSha256?: string;
  createdBy?: string;
  createdAt: string;
  finishedAt?: string;
}

export interface QuarantineEntry {
  id: string;
  runId: string;
  testCaseId?: string;
  testCaseKey?: string;
  path?: string;
  stage: string;
  diagnostics: Diagnostic[];
  content?: string;
  createdAt: string;
  resolvedAt?: string;
}

// --- tree -----------------------------------------------------------------------------------------------------

export interface TreeNode {
  name: string;
  path: string;
  /** Set for files. */
  entry?: RepositoryEntry;
  children: TreeNode[];
}

/** Folders first, then files, each alphabetically; every folder holds at least one file (no empty placeholders). */
export function buildTree(files: readonly RepositoryEntry[]): TreeNode {
  const root: TreeNode = { name: "", path: "", children: [] };
  for (const f of files) {
    const parts = f.path.split("/");
    let node = root;
    parts.forEach((part, i) => {
      const path = parts.slice(0, i + 1).join("/");
      const isFile = i === parts.length - 1;
      let child = node.children.find(
        (c) => c.name === part && !c.entry === !isFile,
      );
      if (!child) {
        child = {
          name: part,
          path,
          children: [],
          ...(isFile ? { entry: f } : {}),
        };
        node.children.push(child);
      }
      node = child;
    });
  }
  const sort = (n: TreeNode): void => {
    n.children.sort((a, b) =>
      !a.entry === !b.entry ? a.name.localeCompare(b.name) : a.entry ? 1 : -1,
    );
    n.children.forEach(sort);
  };
  sort(root);
  return root;
}

// --- syntax highlighting (no dependency) ----------------------------------------------------------------------

export type TokenType =
  "keyword" | "string" | "comment" | "number" | "type" | "plain";
export interface Token {
  type: TokenType;
  text: string;
}

const KEYWORDS = new Set(
  (
    "import export from default const let var function return async await if else for of in while do " +
    "switch case break continue new try catch finally throw class extends interface type as typeof " +
    "instanceof true false null undefined this void declare readonly"
  ).split(" "),
);

const TOKEN =
  /(\/\/[^\n]*|\/\*[\s\S]*?\*\/)|("(?:[^"\\\n]|\\.)*"|'(?:[^'\\\n]|\\.)*'|`(?:[^`\\]|\\.)*`)|(\b\d+(?:\.\d+)?\b)|([A-Za-z_$][\w$]*)/g;

/** Tokens of TypeScript or JSON source; concatenating their text gives the source back unchanged. */
export function tokenize(source: string): Token[] {
  const out: Token[] = [];
  let last = 0;
  for (const m of source.matchAll(TOKEN)) {
    const at = m.index;
    if (at > last) out.push({ type: "plain", text: source.slice(last, at) });
    const [text, comment, str, num, word] = m;
    let type: TokenType = "plain";
    if (comment) type = "comment";
    else if (str) type = "string";
    else if (num) type = "number";
    else if (word)
      type = KEYWORDS.has(word)
        ? "keyword"
        : /^[A-Z]/.test(word)
          ? "type"
          : "plain";
    const prev = out[out.length - 1];
    if (type === "plain" && prev?.type === "plain") prev.text += text;
    else out.push({ type, text });
    last = at + text.length;
  }
  if (last < source.length) {
    const prev = out[out.length - 1];
    if (prev?.type === "plain") prev.text += source.slice(last);
    else out.push({ type: "plain", text: source.slice(last) });
  }
  return out;
}

// --- line diff --------------------------------------------------------------------------------------------------

export interface DiffLine {
  kind: "same" | "added" | "removed";
  text: string;
  /** 1-based line numbers in the old / new text. */
  from?: number;
  to?: number;
}

/** Above this many line pairs the diff falls back to "everything removed, everything added" (bounded memory). */
export const MAX_DIFF_CELLS = 4_000_000;

/** Line diff by longest common subsequence. */
export function diffLines(a: string, b: string): DiffLine[] {
  const x = a.split("\n");
  const y = b.split("\n");
  if (x.length * y.length > MAX_DIFF_CELLS)
    return [
      ...x.map((text, i) => ({ kind: "removed" as const, text, from: i + 1 })),
      ...y.map((text, i) => ({ kind: "added" as const, text, to: i + 1 })),
    ];
  const n = x.length;
  const m = y.length;
  const lcs: Uint32Array[] = Array.from(
    { length: n + 1 },
    () => new Uint32Array(m + 1),
  );
  for (let i = n - 1; i >= 0; i--)
    for (let j = m - 1; j >= 0; j--)
      lcs[i]![j] =
        x[i] === y[j]
          ? lcs[i + 1]![j + 1]! + 1
          : Math.max(lcs[i + 1]![j]!, lcs[i]![j + 1]!);
  const out: DiffLine[] = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (x[i] === y[j]) {
      out.push({ kind: "same", text: x[i]!, from: i + 1, to: j + 1 });
      i++;
      j++;
    } else if (lcs[i + 1]![j]! >= lcs[i]![j + 1]!) {
      out.push({ kind: "removed", text: x[i]!, from: i + 1 });
      i++;
    } else {
      out.push({ kind: "added", text: y[j]!, to: j + 1 });
      j++;
    }
  }
  for (; i < n; i++) out.push({ kind: "removed", text: x[i]!, from: i + 1 });
  for (; j < m; j++) out.push({ kind: "added", text: y[j]!, to: j + 1 });
  return out;
}

/** Diagnostics of one file, errors first, then by line. */
export function diagnosticsFor(
  diagnostics: readonly Diagnostic[],
  path: string,
): Diagnostic[] {
  return diagnostics
    .filter((d) => d.path === path)
    .sort(
      (a, b) =>
        (a.severity === b.severity ? 0 : a.severity === "ERROR" ? -1 : 1) ||
        (a.line ?? 0) - (b.line ?? 0),
    );
}
