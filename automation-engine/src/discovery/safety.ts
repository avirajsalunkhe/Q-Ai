/**
 * Safe exploration policy. Discovery is read-only: it navigates links and clicks only controls whose semantics say
 * they reveal content. Labels and GET requests are not trusted to be harmless — a link or request whose URL or
 * label names a state-changing action is never followed, and unknown controls are never clicked.
 */

/** Words that name state-changing actions (matched as whole words in URLs and labels). */
export const UNSAFE_WORDS = new Set([
  "logout",
  "logoff",
  "signout",
  "delete",
  "del",
  "remove",
  "destroy",
  "erase",
  "reset",
  "purge",
  "drop",
  "truncate",
  "wipe",
  "clear",
  "flush",
  "approve",
  "reject",
  "decline",
  "deny",
  "cancel",
  "archive",
  "restore",
  "disable",
  "enable",
  "deactivate",
  "activate",
  "suspend",
  "ban",
  "block",
  "unblock",
  "lock",
  "unlock",
  "unsubscribe",
  "subscribe",
  "pay",
  "checkout",
  "purchase",
  "transfer",
  "refund",
  "charge",
  "submit",
  "send",
  "publish",
  "unpublish",
  "deploy",
  "rollback",
  "restart",
  "shutdown",
  "reboot",
  "revoke",
  "rotate",
  "regenerate",
  "import",
  "upload",
  "export",
  "download",
  "install",
  "uninstall",
  "impersonate",
  "confirm",
  "merge",
  "terminate",
  "kill",
  "execute",
  "run",
  "trigger",
  "sync",
  "save",
  "update",
  "create",
  "add",
  "new",
  "edit",
  "duplicate",
  "copy",
  "move",
  "assign",
  "unassign",
  "invite",
  "accept",
  "close",
]);

/** Two-word actions ("sign out", "log out", "mark as read"). */
const UNSAFE_PHRASES = [
  "sign out",
  "log out",
  "log off",
  "mark as",
  "close account",
  "end session",
];

/** Words that make a control a harmless "open a creation dialog" button (the dialog's submit is never clicked). */
const DIALOG_OPENER_WORDS = new Set(["new", "add", "create", "edit"]);

const DOWNLOAD_EXTENSIONS =
  /\.(csv|tsv|xlsx?|docx?|pptx?|pdf|zip|gz|tgz|7z|rar|exe|msi|dmg|apk|iso|bin|json|xml)$/i;

/** Splits text into lowercase words, also at camelCase and digit boundaries. */
export function words(text: string): string[] {
  return text
    .replace(/([a-z])([A-Z])/g, "$1 $2")
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter(Boolean);
}

export function unsafeWord(text: string): string | undefined {
  const lower = ` ${text.toLowerCase().replace(/\s+/g, " ")} `;
  for (const phrase of UNSAFE_PHRASES)
    if (lower.includes(` ${phrase} `)) return phrase;
  return words(text).find((w) => UNSAFE_WORDS.has(w));
}

export interface LinkDecision {
  follow: boolean;
  kind: "NAVIGATION" | "BLOCKED" | "DOWNLOAD" | "EXTERNAL";
  reason?: string;
}

/**
 * Whether a link may be followed. URL path and query and the visible label are checked for unsafe actions, plus the
 * environment's own blocked patterns (case-insensitive substrings of the path).
 */
export function classifyLink(
  url: string,
  label: string,
  startOrigin: string,
  denyPatterns: string[],
  hasDownloadAttribute = false,
): LinkDecision {
  let u: URL;
  try {
    u = new URL(url);
  } catch {
    return { follow: false, kind: "BLOCKED", reason: "invalid URL" };
  }
  if (u.protocol !== "http:" && u.protocol !== "https:") {
    return {
      follow: false,
      kind: "BLOCKED",
      reason: `${u.protocol} links are not followed`,
    };
  }
  if (u.origin !== startOrigin)
    return { follow: false, kind: "EXTERNAL", reason: "other origin" };
  if (hasDownloadAttribute || DOWNLOAD_EXTENSIONS.test(u.pathname)) {
    return {
      follow: false,
      kind: "DOWNLOAD",
      reason: "downloads are not opened",
    };
  }
  const urlText = `${decodeSafe(u.pathname)} ${[...u.searchParams.keys()].join(" ")} ${[...u.searchParams.values()].join(" ")} ${u.hash}`;
  const fromUrl = unsafeWord(urlText);
  if (fromUrl)
    return {
      follow: false,
      kind: "BLOCKED",
      reason: `URL names a state-changing action ("${fromUrl}")`,
    };
  const fromLabel = unsafeWord(label);
  if (fromLabel)
    return {
      follow: false,
      kind: "BLOCKED",
      reason: `label names a state-changing action ("${fromLabel}")`,
    };
  const path = decodeSafe(u.pathname + u.search).toLowerCase();
  const denied = denyPatterns.find((p) => p && path.includes(p.toLowerCase()));
  if (denied)
    return {
      follow: false,
      kind: "BLOCKED",
      reason: "blocked by the environment's restrictions",
    };
  return { follow: true, kind: "NAVIGATION" };
}

/** Facts about a clickable element, read from the live DOM. */
export interface ControlFacts {
  tag: string;
  role: string | null;
  type: string | null;
  label: string;
  ariaExpanded: string | null;
  ariaControls: string | null;
  ariaHaspopup: string | null;
  ariaSelected: string | null;
  inForm: boolean;
  isSummary: boolean;
  hasHref: boolean;
  hasOnclick: boolean;
}

export interface ControlDecision {
  safety: "REVEAL" | "BLOCKED" | "UNCLASSIFIED";
  component?: "TAB" | "ACCORDION" | "DIALOG" | "MENU";
  reason?: string;
}

/**
 * Only controls whose ARIA/HTML semantics say they reveal content are clicked: tabs, disclosure toggles
 * (aria-expanded + aria-controls, <summary>), menus and dialog openers that control an element on the page.
 * Submit buttons, controls named after an action and everything unclassified are never clicked.
 */
export function classifyControl(f: ControlFacts): ControlDecision {
  const type = (f.type ?? "").toLowerCase();
  if (
    type === "submit" ||
    type === "reset" ||
    type === "image" ||
    (f.tag === "button" && f.inForm && type !== "button")
  ) {
    return { safety: "BLOCKED", reason: "form submission" };
  }
  if (f.tag === "input" && type !== "button") {
    return { safety: "UNCLASSIFIED", reason: "input control" };
  }
  if (f.hasHref)
    return {
      safety: "UNCLASSIFIED",
      reason: "link (followed by navigation, not clicked)",
    };
  const unsafe = unsafeWord(f.label);
  const role = (f.role ?? "").toLowerCase();
  const popup = (f.ariaHaspopup ?? "").toLowerCase();
  if (role === "tab" && f.ariaControls && (!unsafe || unsafe === "new")) {
    return { safety: "REVEAL", component: "TAB" };
  }
  if (f.isSummary && !unsafe)
    return { safety: "REVEAL", component: "ACCORDION" };
  if (f.ariaExpanded !== null && f.ariaControls) {
    if (unsafe)
      return {
        safety: "BLOCKED",
        reason: `label names a state-changing action ("${unsafe}")`,
      };
    if (popup === "menu" || popup === "true" || role === "menuitem")
      return { safety: "REVEAL", component: "MENU" };
    if (popup === "dialog") return { safety: "REVEAL", component: "DIALOG" };
    return { safety: "REVEAL", component: "ACCORDION" };
  }
  if (popup === "dialog" && f.ariaControls) {
    // "New product" opens a dialog with a form: opening is safe, the form inside is never submitted.
    if (!unsafe || DIALOG_OPENER_WORDS.has(unsafe))
      return { safety: "REVEAL", component: "DIALOG" };
    return {
      safety: "BLOCKED",
      reason: `label names a state-changing action ("${unsafe}")`,
    };
  }
  if ((popup === "menu" || popup === "listbox") && f.ariaControls && !unsafe) {
    return { safety: "REVEAL", component: "MENU" };
  }
  if (unsafe)
    return {
      safety: "BLOCKED",
      reason: `label names a state-changing action ("${unsafe}")`,
    };
  return {
    safety: "UNCLASSIFIED",
    reason: f.label ? "no reveal semantics" : "unlabelled control",
  };
}

/** Request methods that may change state. */
export function isSafeMethod(method: string): boolean {
  return method === "GET" || method === "HEAD" || method === "OPTIONS";
}

function decodeSafe(s: string): string {
  try {
    return decodeURIComponent(s);
  } catch {
    return s;
  }
}
