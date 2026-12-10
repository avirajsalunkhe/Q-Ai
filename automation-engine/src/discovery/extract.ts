import type { Page } from "playwright";
import type { ControlFacts } from "./safety.js";

export interface LinkInfo {
  label: string;
  url?: string;
}

export interface RawElement {
  kind: string;
  role?: string;
  name: string;
  locator: string;
  attributes?: Record<string, string | number | boolean | null>;
}

export interface RawControl {
  /** data-qai-ref value set on the element for this page load (removed again by cleanup). */
  ref: string;
  locator: string;
  facts: ControlFacts;
}

export interface PageExtract {
  title: string;
  headings: string[];
  breadcrumbs: LinkInfo[];
  navPath: LinkInfo[];
  subNav: LinkInfo[];
  links: Array<LinkInfo & { url: string; download: boolean }>;
  elements: RawElement[];
  controls: RawControl[];
  components: Record<string, number>;
  skeleton: string;
  auth: { password: boolean; otp: boolean; captcha: boolean };
  deniedText: boolean;
}

/**
 * Reads the structure of the current page. Never reads field values. Controls are marked with data-qai-ref for
 * clicking when refPrefix is non-empty; re-reads after a reveal pass "" so earlier marks stay valid.
 */
export function extractPage(
  page: Page,
  refPrefix: string,
): Promise<PageExtract> {
  return page.evaluate((prefix: string): PageExtract => {
    const MAX_ELEMENTS = 300;
    const clean = (s: string | null | undefined, max = 200): string =>
      (s ?? "").replace(/\s+/g, " ").trim().slice(0, max);
    const q = (s: string): string =>
      `'${s.replace(/\\/g, "\\\\").replace(/'/g, "\\'")}'`;
    const visible = (el: Element): boolean => {
      const r = (el as HTMLElement).getBoundingClientRect?.();
      const style = window.getComputedStyle(el);
      return (
        !!r &&
        r.width > 0 &&
        r.height > 0 &&
        style.visibility !== "hidden" &&
        style.display !== "none"
      );
    };
    const implicitRole = (el: Element): string => {
      const explicit = el.getAttribute("role");
      if (explicit) return explicit.split(" ")[0] ?? explicit;
      const tag = el.tagName.toLowerCase();
      if (tag === "a" && el.hasAttribute("href")) return "link";
      if (tag === "button" || tag === "summary") return "button";
      if (tag === "select")
        return (el as HTMLSelectElement).multiple ? "listbox" : "combobox";
      if (tag === "textarea") return "textbox";
      if (tag === "input") {
        const t = ((el as HTMLInputElement).type || "text").toLowerCase();
        if (t === "checkbox") return "checkbox";
        if (t === "radio") return "radio";
        if (t === "number") return "spinbutton";
        if (t === "search") return "searchbox";
        if (t === "range") return "slider";
        if (t === "button" || t === "submit" || t === "reset" || t === "image")
          return "button";
        return "textbox";
      }
      if (tag === "nav") return "navigation";
      if (tag === "table") return "table";
      if (tag === "dialog") return "dialog";
      if (/^h[1-6]$/.test(tag)) return "heading";
      if (tag === "form") return "form";
      return "";
    };
    const nameOf = (el: Element): string => {
      const aria = el.getAttribute("aria-label");
      if (aria) return clean(aria);
      const labelledBy = el.getAttribute("aria-labelledby");
      if (labelledBy) {
        const t = labelledBy
          .split(/\s+/)
          .map((id) => document.getElementById(id)?.textContent ?? "")
          .join(" ");
        if (clean(t)) return clean(t);
      }
      const labels = (el as HTMLInputElement).labels;
      if (labels && labels.length) {
        // The label's own text without the text of the control inside it.
        const label = labels[0] as HTMLLabelElement;
        const copy = label.cloneNode(true) as HTMLElement;
        copy
          .querySelectorAll("input, select, textarea")
          .forEach((c) => c.remove());
        if (clean(copy.textContent)) return clean(copy.textContent);
      }
      const tag = el.tagName.toLowerCase();
      if (tag === "input") {
        const t = (el as HTMLInputElement).type;
        if (t === "button" || t === "submit" || t === "reset")
          return clean((el as HTMLInputElement).value);
        return clean(el.getAttribute("placeholder") ?? el.getAttribute("name"));
      }
      if (tag === "img") return clean(el.getAttribute("alt"));
      const text = clean(el.textContent, 120);
      return text || clean(el.getAttribute("title"));
    };
    const cssPath = (el: Element): string => {
      const parts: string[] = [];
      let cur: Element | null = el;
      while (cur && cur !== document.body && parts.length < 8) {
        const tag = cur.tagName.toLowerCase();
        const parent: Element | null = cur.parentElement;
        if (!parent) break;
        const same = Array.from(parent.children).filter(
          (c) => c.tagName === cur!.tagName,
        );
        parts.unshift(
          same.length > 1
            ? `${tag}:nth-of-type(${same.indexOf(cur) + 1})`
            : tag,
        );
        cur = parent;
      }
      return parts.join(" > ");
    };
    const locatorOf = (el: Element): string => {
      const testId =
        el.getAttribute("data-testid") ??
        el.getAttribute("data-test") ??
        el.getAttribute("data-qa");
      if (testId) return `getByTestId(${q(clean(testId, 100))})`;
      const role = implicitRole(el);
      const name = nameOf(el);
      if (role && name && role !== "form")
        return `getByRole(${q(role)}, { name: ${q(name.slice(0, 100))} })`;
      const id = el.getAttribute("id");
      if (
        id &&
        /^[A-Za-z][\w-]{0,80}$/.test(id) &&
        document.querySelectorAll(`#${CSS.escape(id)}`).length === 1
      ) {
        return `locator(${q(`#${id}`)})`;
      }
      return `locator(${q(cssPath(el))})`;
    };

    // --- navigation evidence ---------------------------------------------------------------------------------
    const breadcrumbRoot = document.querySelector(
      'nav[aria-label*="breadcrumb" i], [aria-label*="breadcrumb" i], .breadcrumb, .breadcrumbs, [itemtype*="BreadcrumbList"]',
    );
    const breadcrumbs: LinkInfo[] = [];
    if (breadcrumbRoot) {
      const items = breadcrumbRoot.querySelectorAll("li").length
        ? Array.from(breadcrumbRoot.querySelectorAll("li"))
        : Array.from(breadcrumbRoot.querySelectorAll("a, span"));
      for (const item of items.slice(0, 25)) {
        const a = item.matches("a[href]")
          ? item
          : item.querySelector("a[href]");
        const label = clean((a ?? item).textContent);
        if (!label) continue;
        breadcrumbs.push(
          a ? { label, url: (a as HTMLAnchorElement).href } : { label },
        );
      }
    }
    const isPagination = (n: Element): boolean =>
      /pagination|pager/i.test(
        `${n.getAttribute("aria-label") ?? ""} ${n.className}`,
      );
    const isSubNavigation = (n: Element): boolean =>
      /section|sub|local|secondary|tab|view|side/i.test(
        n.getAttribute("aria-label") ?? "",
      ) || !!n.closest("main");
    const navs = Array.from(
      document.querySelectorAll('nav, [role="navigation"]'),
    ).filter(
      (n) =>
        n !== breadcrumbRoot &&
        !breadcrumbRoot?.contains(n) &&
        !isPagination(n),
    );
    const navPath: LinkInfo[] = [];
    const subNav: LinkInfo[] = [];
    for (const nav of navs) {
      const anchors = Array.from(
        nav.querySelectorAll("a[href]"),
      ) as HTMLAnchorElement[];
      if (isSubNavigation(nav)) {
        for (const a of anchors.slice(0, 50 - subNav.length)) {
          const label = clean(a.textContent);
          if (label) subNav.push({ label, url: a.href });
        }
        continue;
      }
      const active = anchors.find(
        (a) =>
          (a.getAttribute("aria-current") &&
            a.getAttribute("aria-current") !== "false") ||
          a.classList.contains("active") ||
          a.parentElement?.classList.contains("active") ||
          a.getAttribute("aria-selected") === "true",
      );
      if (active && navPath.length < 25) {
        const label = clean(active.textContent);
        if (label) navPath.push({ label, url: active.href });
      }
    }

    const links = (
      Array.from(document.querySelectorAll("a[href]")) as HTMLAnchorElement[]
    )
      .slice(0, 500)
      .map((a) => ({
        label: clean(a.textContent) || clean(a.getAttribute("aria-label")),
        url: a.href,
        download: a.hasAttribute("download"),
      }))
      .filter((l) => l.url);

    // --- elements --------------------------------------------------------------------------------------------
    const elements: RawElement[] = [];
    const components: Record<string, number> = {};
    const count = (k: string): void => {
      components[k] = (components[k] ?? 0) + 1;
    };
    const push = (
      kind: string,
      el: Element,
      attributes?: RawElement["attributes"],
    ): void => {
      if (elements.length >= MAX_ELEMENTS) return;
      const role = implicitRole(el);
      // Present but not shown (closed dialog, inactive tab panel): a reveal click may show it later.
      const attrs = visible(el) ? attributes : { ...(attributes ?? {}), hidden: true };
      elements.push({
        kind,
        name: nameOf(el),
        locator: locatorOf(el),
        ...(role ? { role } : {}),
        ...(attrs ? { attributes: attrs } : {}),
      });
    };
    document.querySelectorAll("h1, h2, h3").forEach((h) => {
      if (elements.filter((e) => e.kind === "HEADING").length < 30)
        push("HEADING", h, { level: Number(h.tagName[1]) });
    });
    if (breadcrumbRoot) {
      count("breadcrumbs");
      push("BREADCRUMB", breadcrumbRoot, { items: breadcrumbs.length });
    }
    for (const nav of navs) {
      count("navigation");
      push("NAVIGATION", nav, {
        links: nav.querySelectorAll("a[href]").length,
      });
    }
    document
      .querySelectorAll(
        'nav[aria-label*="pagination" i], .pagination, [role="navigation"][aria-label*="page" i]',
      )
      .forEach((n) => {
        count("pagination");
        push("PAGINATION", n, { links: n.querySelectorAll("a[href]").length });
      });
    document.querySelectorAll("form").forEach((f) => {
      const method = (f.getAttribute("method") ?? "get").toUpperCase();
      let action = "";
      try {
        action = new URL(f.getAttribute("action") ?? "", location.href)
          .pathname;
      } catch {
        action = "";
      }
      const fields = f.querySelectorAll(
        "input:not([type=hidden]), select, textarea",
      ).length;
      const isFilter =
        f.getAttribute("role") === "search" ||
        /filter|search/i.test(f.getAttribute("aria-label") ?? "") ||
        (method === "GET" && fields > 0 && fields <= 6);
      count(isFilter ? "filters" : "forms");
      push(isFilter ? "FILTER" : "FORM", f, { method, action, fields });
    });
    document.querySelectorAll("input, select, textarea").forEach((el) => {
      const input = el as HTMLInputElement;
      const tag = el.tagName.toLowerCase();
      const type = tag === "input" ? (input.type || "text").toLowerCase() : tag;
      if (
        type === "hidden" ||
        type === "submit" ||
        type === "button" ||
        type === "reset" ||
        type === "image"
      )
        return;
      const attrs: Record<string, string | number | boolean | null> = { type };
      const copy = (name: string): void => {
        const v = el.getAttribute(name);
        if (v !== null) attrs[name] = v === "" ? true : v.slice(0, 200);
      };
      [
        "name",
        "required",
        "minlength",
        "maxlength",
        "pattern",
        "min",
        "max",
        "step",
        "inputmode",
        "autocomplete",
        "placeholder",
        "multiple",
        "accept",
        "readonly",
        "disabled",
        "aria-required",
        "aria-invalid",
      ].forEach(copy);
      if (el.closest("form")) attrs["inForm"] = true;
      if (el.closest("dialog, [role=dialog]")) attrs["inDialog"] = true;
      push(
        tag === "select" ? "SELECT" : tag === "textarea" ? "TEXTAREA" : "INPUT",
        el,
        attrs,
      );
    });
    document
      .querySelectorAll("table, [role=grid], [role=table]")
      .forEach((t) => {
        count("tables");
        const headers = Array.from(
          t.querySelectorAll("th, [role=columnheader]"),
        )
          .map((h) => clean(h.textContent, 60))
          .slice(0, 20);
        push("TABLE", t, {
          columns: headers.join(" | ").slice(0, 300),
          rows: t.querySelectorAll("tr, [role=row]").length,
        });
      });
    document
      .querySelectorAll("dialog, [role=dialog], [role=alertdialog]")
      .forEach((d) => {
        count("dialogs");
        push("DIALOG", d, {
          open: (d as HTMLDialogElement).open ?? visible(d),
        });
      });
    document.querySelectorAll("[role=menu], [role=menubar]").forEach((m) => {
      count("menus");
      push("MENU", m);
    });
    document.querySelectorAll("[role=tab]").forEach((t) => {
      count("tabs");
      push("TAB", t, {
        selected: t.getAttribute("aria-selected") === "true",
        controls: t.getAttribute("aria-controls"),
      });
    });
    document
      .querySelectorAll("details, [aria-expanded]:not([role=tab])")
      .forEach((d) => {
        count("accordions");
        if (d.tagName.toLowerCase() === "details")
          push("ACCORDION", d.querySelector("summary") ?? d, {
            open: (d as HTMLDetailsElement).open,
          });
      });
    (Array.from(document.querySelectorAll("a[href]")) as HTMLAnchorElement[])
      .slice(0, 100)
      .forEach((a) =>
        push("LINK", a, {
          href: (() => {
            try {
              const u = new URL(a.href);
              return u.origin === location.origin ? u.pathname : u.origin;
            } catch {
              return "";
            }
          })(),
        }),
      );

    // --- controls (classified by the safety policy in the worker) ----------------------------------------------
    const controls: RawControl[] = [];
    const candidates = Array.from(
      document.querySelectorAll(
        "button, [role=button], [role=tab], [role=menuitem], summary, input[type=button], input[type=submit], input[type=reset], [aria-expanded], [aria-haspopup]",
      ),
    );
    let n = 0;
    for (const el of candidates) {
      if (controls.length >= 150) break;
      if (
        el.tagName.toLowerCase() === "a" &&
        el.hasAttribute("href") &&
        !el.hasAttribute("aria-expanded")
      )
        continue;
      const ref = `${prefix}-${n++}`;
      if (prefix) el.setAttribute("data-qai-ref", ref);
      const input = el as HTMLInputElement;
      controls.push({
        ref,
        locator: locatorOf(el),
        facts: {
          tag: el.tagName.toLowerCase(),
          role: el.getAttribute("role"),
          type:
            el.getAttribute("type") ??
            (el.tagName.toLowerCase() === "input" ? input.type : null),
          label: nameOf(el),
          ariaExpanded: el.getAttribute("aria-expanded"),
          ariaControls: el.getAttribute("aria-controls"),
          ariaHaspopup: el.getAttribute("aria-haspopup"),
          ariaSelected: el.getAttribute("aria-selected"),
          inForm: !!el.closest("form"),
          isSummary: el.tagName.toLowerCase() === "summary",
          hasHref: el.hasAttribute("href"),
          hasOnclick: el.hasAttribute("onclick"),
        },
      });
    }

    // --- structure signature: tags and roles, repeated siblings collapsed (data changes do not alter it) --------
    const skeletonOf = (el: Element, depth: number): string => {
      if (depth > 12) return "";
      const tag = el.tagName.toLowerCase();
      if (["script", "style", "noscript", "template", "svg"].includes(tag))
        return "";
      const role = el.getAttribute("role");
      const kids: string[] = [];
      for (const child of Array.from(el.children)) {
        const s = skeletonOf(child, depth + 1);
        if (!s) continue;
        if (kids[kids.length - 1] === s || kids[kids.length - 1] === `${s}*`)
          kids[kids.length - 1] = `${s}*`;
        else kids.push(s);
      }
      return `${tag}${role ? `[${role}]` : ""}${kids.length ? `(${kids.join(",")})` : ""}`;
    };
    const root = document.querySelector("main") ?? document.body;
    const skeleton = root ? skeletonOf(root, 0).slice(0, 200_000) : "";

    const bodyText = clean(
      document.querySelector("main")?.textContent ??
        document.body?.textContent ??
        "",
      2000,
    );
    return {
      title: clean(document.title, 500),
      // Only headings shown on load: those inside closed dialogs, collapsed sections and inactive tabs are not
      // part of the page as a visitor first sees it (they are recorded as revealed elements instead).
      headings: Array.from(document.querySelectorAll("h1, h2, h3"))
        .filter(visible)
        .map((h) => clean(h.textContent))
        .filter(Boolean)
        .slice(0, 30),
      breadcrumbs,
      navPath,
      subNav,
      links,
      elements,
      controls,
      components,
      skeleton,
      auth: {
        password: Array.from(
          document.querySelectorAll("input[type=password]"),
        ).some(visible),
        otp: Array.from(
          document.querySelectorAll(
            'input[autocomplete="one-time-code"], input[name*="otp" i], input[name*="totp" i], input[name="code"][inputmode="numeric"]',
          ),
        ).some(visible),
        captcha: !!document.querySelector(
          'iframe[src*="recaptcha"], iframe[src*="hcaptcha"], iframe[src*="turnstile"], .g-recaptcha, .h-captcha, .cf-turnstile, [data-sitekey]',
        ),
      },
      deniedText:
        /access denied|forbidden|not authori[sz]ed|permission denied|do not have permission|don't have permission/i.test(
          `${document.title} ${bodyText}`,
        ),
    };
  }, refPrefix);
}

/** Removes the data-qai-ref markers this page load received. */
export async function clearMarkers(page: Page): Promise<void> {
  await page.evaluate(() => {
    document
      .querySelectorAll("[data-qai-ref], [data-qai-mask]")
      .forEach((el) => {
        el.removeAttribute("data-qai-ref");
        el.removeAttribute("data-qai-mask");
      });
  });
}

/**
 * Sanitized DOM snapshot: structure and allow-listed attributes only. No scripts or styles, no field values, no
 * hidden inputs, URLs without query strings, text truncated. Redacted again in the worker and the backend.
 */
export function snapshotDom(page: Page): Promise<string> {
  return page.evaluate((): string => {
    const MAX = 400_000;
    const ALLOWED = new Set([
      "id",
      "role",
      "name",
      "type",
      "for",
      "title",
      "alt",
      "method",
      "required",
      "disabled",
      "readonly",
      "minlength",
      "maxlength",
      "pattern",
      "min",
      "max",
      "step",
      "placeholder",
      "data-testid",
      "colspan",
      "rowspan",
      "open",
      "hidden",
      "lang",
    ]);
    const SKIP = new Set([
      "script",
      "style",
      "noscript",
      "template",
      "iframe",
      "object",
      "embed",
      "canvas",
      "video",
      "audio",
      "svg",
    ]);
    const esc = (s: string): string =>
      s
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;");
    const urlPath = (raw: string): string => {
      try {
        const u = new URL(raw, location.href);
        return u.origin === location.origin
          ? u.pathname
          : `${u.origin}${u.pathname}`;
      } catch {
        return "";
      }
    };
    let out = "";
    const walk = (node: Node, depth: number): void => {
      if (out.length > MAX || depth > 40) return;
      if (node.nodeType === Node.TEXT_NODE) {
        const t = (node.textContent ?? "").replace(/\s+/g, " ").trim();
        if (t) out += esc(t.slice(0, 200));
        return;
      }
      if (node.nodeType !== Node.ELEMENT_NODE) return;
      const el = node as Element;
      const tag = el.tagName.toLowerCase();
      if (SKIP.has(tag)) return;
      if (tag === "input" && (el as HTMLInputElement).type === "hidden") return;
      let attrs = "";
      for (const a of Array.from(el.attributes)) {
        const name = a.name.toLowerCase();
        if (name.startsWith("data-qai")) continue;
        if (ALLOWED.has(name) || name.startsWith("aria-"))
          attrs += ` ${name}="${esc(a.value.slice(0, 200))}"`;
        else if (name === "href" || name === "action" || name === "src")
          attrs += ` ${name}="${esc(urlPath(a.value))}"`;
        else if (name === "class")
          attrs += ` class="${esc(a.value.slice(0, 120))}"`;
      }
      out += `<${tag}${attrs}>`;
      if (tag === "textarea" || tag === "select") {
        if (tag === "select") {
          for (const o of Array.from((el as HTMLSelectElement).options).slice(
            0,
            50,
          ))
            out += `<option>${esc((o.textContent ?? "").trim().slice(0, 80))}</option>`;
        }
      } else {
        for (const child of Array.from(el.childNodes)) walk(child, depth + 1);
      }
      if (!["input", "img", "br", "hr", "meta", "link"].includes(tag))
        out += `</${tag}>`;
    };
    walk(document.documentElement, 0);
    return out.slice(0, MAX);
  });
}

/** Marks leaf elements whose text holds personal data or secrets so screenshots mask them. Returns the count. */
export function markSensitive(page: Page): Promise<number> {
  return page.evaluate((): number => {
    const patterns = [
      /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/,
      /\b(?:\d[ -]?){12,18}\d\b/,
      /\b\d{9,}\b/,
      /(?:\+\d{1,3}[ .-]?)?(?:\(\d{2,4}\)[ .-]?)?\d{3,4}[ .-]\d{3,4}/,
      /\beyJ[A-Za-z0-9_-]{5,}\./,
    ];
    let n = 0;
    for (const el of Array.from(document.body?.querySelectorAll("*") ?? [])) {
      if (el.children.length > 0) continue;
      const t = el.textContent ?? "";
      if (t && patterns.some((p) => p.test(t))) {
        el.setAttribute("data-qai-mask", "1");
        n += 1;
      }
    }
    return n;
  });
}
