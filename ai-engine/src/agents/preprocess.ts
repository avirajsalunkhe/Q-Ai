import type { CrawlResult } from "@qai/contracts";

/**
 * Deterministic preprocessing (no AI): compacts crawl evidence and project context before anything reaches a
 * model, so prompts stay small, stable (cache-friendly) and free of values the crawler never records anyway.
 */

export interface CompactPage {
  url: string;
  title: string;
  headings: string[];
  forms: Array<{ method: string; fields: string[] }>;
  buttons: string[];
}

export interface CompactCrawl {
  startUrl: string;
  pages: CompactPage[];
  endpoints: Array<{
    method: string;
    path: string;
    statuses: number[];
    count: number;
  }>;
  blockedCount: number;
  truncated: boolean;
}

const ID_SEGMENT =
  /^(?:\d+|[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{24,})$/i;

/** Replaces id-like path segments with ":id" and drops the query string, so endpoints group by route. */
export function routeOf(url: string): string {
  try {
    const u = new URL(url);
    const path = u.pathname
      .split("/")
      .map((s) => (ID_SEGMENT.test(s) ? ":id" : s))
      .join("/");
    return `${u.origin}${path}`;
  } catch {
    return url.split("?")[0] ?? url;
  }
}

export function compactCrawl(crawl: CrawlResult): CompactCrawl {
  const endpoints = new Map<
    string,
    { method: string; path: string; statuses: Set<number>; count: number }
  >();
  for (const e of crawl.endpoints) {
    const path = routeOf(e.url);
    const key = `${e.method} ${path}`;
    const entry = endpoints.get(key) ?? {
      method: e.method,
      path,
      statuses: new Set<number>(),
      count: 0,
    };
    entry.count += 1;
    if (typeof e.status === "number") entry.statuses.add(e.status);
    endpoints.set(key, entry);
  }
  return {
    startUrl: crawl.startUrl,
    pages: crawl.pages.map((p) => ({
      url: p.url,
      title: p.title,
      headings: p.headings.slice(0, 8),
      forms: p.forms.map((f) => ({
        method: f.method,
        fields: f.fields
          .map((x) => `${x.name}:${x.type}${x.required ? "*" : ""}`)
          .slice(0, 25),
      })),
      buttons: p.buttons.slice(0, 12),
    })),
    endpoints: [...endpoints.values()]
      .sort(
        (a, b) =>
          a.path.localeCompare(b.path) || a.method.localeCompare(b.method),
      )
      .slice(0, 80)
      .map((e) => ({ ...e, statuses: [...e.statuses].sort((a, b) => a - b) })),
    blockedCount: crawl.blocked.length,
    truncated: crawl.stats.truncated,
  };
}

/** Keeps the first n items of an array-valued field (deterministic context compression). */
export function firstN<T>(items: T[] | undefined, n: number): T[] {
  return (items ?? []).slice(0, n);
}
