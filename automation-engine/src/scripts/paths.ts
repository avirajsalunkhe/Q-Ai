/**
 * Repository path policy (same rules as the backend's ScriptPaths; a file that breaks them is never published).
 *
 *   package.json, playwright.config.ts, tsconfig.json, readme.md        CONFIG / DOC
 *   fixtures/{name}.ts, helpers/{name}.ts                              FIXTURE / HELPER
 *   test-data/{category}/{module dirs}/{name}.json                     TEST_DATA
 *   {category}/{module dirs}/{name}.spec.ts                            SPEC
 *   manifests/manifest.json                                            MANIFEST (publication only)
 *   baselines/readme.md                                                DOC
 */
export const CATEGORIES = [
  "ui",
  "api",
  "integration",
  "security",
  "accessibility",
  "performance",
  "visual",
] as const;
export type CategoryDir = (typeof CATEGORIES)[number];

export type FileKind =
  "SPEC" | "FIXTURE" | "HELPER" | "TEST_DATA" | "CONFIG" | "MANIFEST" | "DOC";

const DIRECTORY = /^[a-z0-9][a-z0-9_]{0,63}$/;
const FILE = /^[a-z0-9][a-z0-9_]{0,63}(\.[a-z0-9]{1,16}){1,3}$/;
const TOP_FILES = new Set([
  "package.json",
  "playwright.config.ts",
  "tsconfig.json",
  "readme.md",
]);
export const MAX_PATH = 300;

export interface Classified {
  kind: FileKind;
  category?: CategoryDir;
}

/** Kind of a valid repository path, or the reason it is invalid. */
export function classify(path: string): Classified | { error: string } {
  if (
    !path ||
    path.length > MAX_PATH ||
    path.includes("\\") ||
    path.startsWith("/") ||
    path.endsWith("/")
  )
    return { error: "not a repository-relative path" };
  const parts = path.split("/");
  if (parts.length > 12) return { error: "too deep" };
  const file = parts[parts.length - 1]!;
  if (!FILE.test(file))
    return {
      error:
        "file names are lowercase letters, digits and underscores with an extension",
    };
  if (parts.length === 1) {
    if (!TOP_FILES.has(file)) return { error: "unexpected top-level file" };
    return { kind: file.endsWith(".md") ? "DOC" : "CONFIG" };
  }
  const top = parts[0]!;
  const dirsValid = (from: number) =>
    parts.slice(from, -1).every((d) => DIRECTORY.test(d));
  switch (top) {
    case "fixtures":
    case "helpers":
      if (
        parts.length !== 2 ||
        !file.endsWith(".ts") ||
        file.endsWith(".spec.ts")
      )
        return { error: `${top} holds TypeScript modules only` };
      return { kind: top === "fixtures" ? "FIXTURE" : "HELPER" };
    case "manifests":
      return path === "manifests/manifest.json"
        ? { kind: "MANIFEST" }
        : { error: "only manifests/manifest.json" };
    case "baselines":
      return path === "baselines/readme.md"
        ? { kind: "DOC" }
        : { error: "baseline images are written by test execution" };
    case "test-data": {
      const category = parts[1] as CategoryDir;
      if (
        parts.length < 4 ||
        !CATEGORIES.includes(category) ||
        !file.endsWith(".json")
      )
        return {
          error: "test data lives in test-data/{category}/{module}/{name}.json",
        };
      if (!dirsValid(2))
        return { error: "directory names are lowercase_underscore" };
      return { kind: "TEST_DATA", category };
    }
    default: {
      const category = top as CategoryDir;
      if (!CATEGORIES.includes(category))
        return { error: "unknown top-level directory" };
      if (parts.length < 3 || !file.endsWith(".spec.ts"))
        return { error: "specs live in {category}/{module}/{name}.spec.ts" };
      if (!dirsValid(1))
        return { error: "directory names are lowercase_underscore" };
      return { kind: "SPEC", category };
    }
  }
}

/** Relative import specifier from one repository file to another ("ui/a/x.spec.ts" -> "fixtures/index" = "../../fixtures/index"). */
export function relativeImport(fromFile: string, toFile: string): string {
  const from = fromFile.split("/").slice(0, -1);
  const to = toFile.split("/");
  let common = 0;
  while (
    common < from.length &&
    common < to.length - 1 &&
    from[common] === to[common]
  )
    common++;
  const up = from.length - common;
  const rest = to.slice(common).join("/");
  return (up === 0 ? "./" : "../".repeat(up)) + rest;
}

/** Resolves a relative import of {@code fromFile} to a repository path (null when it leaves the repository). */
export function resolveImport(
  fromFile: string,
  specifier: string,
): string | null {
  const parts = fromFile.split("/").slice(0, -1);
  for (const seg of specifier.split("/")) {
    if (seg === "." || seg === "") continue;
    if (seg === "..") {
      if (!parts.length) return null;
      parts.pop();
    } else parts.push(seg);
  }
  return parts.join("/");
}
