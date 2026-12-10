/**
 * Route templates, mirroring the backend's RouteKeys (com.qai.discovery.RouteKeys), which stays authoritative for
 * identity. The explorer uses them only to avoid visiting many URLs of one logical page (ids, query strings).
 */
const NUMERIC = /^\d+$/;
const UUID_LIKE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const HEX_ID = /^[0-9a-f]{16,}$/i;
const OPAQUE_ID = /^(?=.*\d)(?=.*[A-Za-z])[A-Za-z0-9]{16,}$/;

export function isIdSegment(segment: string): boolean {
  return (
    NUMERIC.test(segment) ||
    UUID_LIKE.test(segment) ||
    HEX_ID.test(segment) ||
    OPAQUE_ID.test(segment)
  );
}

function template(rawPath: string): string {
  const parts = rawPath
    .split("/")
    .filter((p) => p && !/^index\.(html?|php|aspx?|jsp)$/i.test(p))
    .map((p) => (isIdSegment(p) ? "{id}" : p.toLowerCase()));
  return parts.length ? `/${parts.join("/")}` : "/";
}

/** Path template plus a client-side route fragment ("#/..."), without host and query. */
export function routeKey(raw: string): string | undefined {
  let u: URL;
  try {
    u = new URL(raw);
  } catch {
    return undefined;
  }
  let route = template(u.pathname);
  const hash = u.hash.startsWith("#") ? u.hash.slice(1) : "";
  if (hash.startsWith("/") || hash.startsWith("!/")) {
    const client = template(hash.startsWith("!") ? hash.slice(1) : hash);
    route = `${route === "/" ? "" : route}#${client}`;
  }
  return route;
}

/** Canonical URL for visit de-duplication: fragment dropped unless it is a client-side route; no user-info. */
export function canonicalUrl(raw: string, base?: string): string | undefined {
  let u: URL;
  try {
    u = new URL(raw, base);
  } catch {
    return undefined;
  }
  if (u.protocol !== "http:" && u.protocol !== "https:") return undefined;
  u.username = "";
  u.password = "";
  if (!(u.hash.startsWith("#/") || u.hash.startsWith("#!/"))) u.hash = "";
  return u.toString();
}

/** URL without query and fragment (for evidence and API observations). */
export function withoutQuery(raw: string): string {
  try {
    const u = new URL(raw);
    return `${u.origin}${u.pathname}`;
  } catch {
    return raw.slice(0, 2048);
  }
}
