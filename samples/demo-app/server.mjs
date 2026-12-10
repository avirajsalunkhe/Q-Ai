// Q-AI controlled sample application ("Acme Back Office") for discovery acceptance tests and demos.
// Plain Node, no dependencies. Never deploy it: it exists to be explored.
//
// It contains what the explorer must handle: sign-in (one account also needs a one-time code that only a person
// can enter), role-dependent navigation rendered by JavaScript, nested modules with breadcrumbs, a subsection URL
// (a tab with its own URL), the same module name in two branches, tabs, accordions, dialogs, tables, filters,
// pagination, validated forms, a JSON API — and actions that change state, some disguised as harmless GET links.
// Every state-changing request is counted in `stats.mutations`, so tests can prove that exploration stayed read-only.
import { createServer } from "node:http";
import { randomBytes, timingSafeEqual } from "node:crypto";
import { pathToFileURL } from "node:url";

const PRODUCTS = Array.from({ length: 12 }, (_, i) => ({
  id: 101 + i,
  name: `Widget ${String.fromCharCode(65 + i)}`,
  sku: `WID-${1000 + i}`,
  category: i % 2 ? "tools" : "parts",
  price: 10 + i,
}));

/**
 * Starts the app. users: { name: { password, role: "admin" | "viewer", otp?: string } }.
 * Returns { url, port, stats, close }.
 */
export async function startDemoApp({
  host = "127.0.0.1",
  port = 0,
  users,
} = {}) {
  if (!users || !Object.keys(users).length)
    throw new Error("users are required");
  const sessions = new Map(); // sid -> { user, role, verified }
  const stats = {
    requests: 0,
    logins: 0,
    mutations: 0,
    mutationLog: [],
    paths: [],
  };

  const mutate = (req, what) => {
    stats.mutations += 1;
    stats.mutationLog.push(`${req.method} ${what}`);
  };

  const server = createServer(async (req, res) => {
    stats.requests += 1;
    const url = new URL(req.url ?? "/", "http://demo.local");
    const path = url.pathname;
    stats.paths.push(`${req.method} ${path}`);
    const session = sessionOf(req, sessions);
    const send = (
      status,
      body,
      type = "text/html; charset=utf-8",
      headers = {},
    ) => {
      res.writeHead(status, {
        "content-type": type,
        "cache-control": "no-store",
        ...headers,
      });
      res.end(body);
    };
    const json = (status, body) =>
      send(status, JSON.stringify(body), "application/json");
    const page = (status, opts) => send(status, layout({ ...opts, session }));

    // --- authentication --------------------------------------------------------------------------------------
    if (path === "/login" && req.method === "GET") {
      return send(200, loginPage(url.searchParams.get("error")));
    }
    if (path === "/login" && req.method === "POST") {
      const form = new URLSearchParams(await body(req));
      const account = users[form.get("username") ?? ""];
      stats.logins += 1;
      if (
        !account ||
        !safeEqual(account.password, form.get("password") ?? "")
      ) {
        return send(303, "", "text/plain", { location: "/login?error=1" });
      }
      const sid = randomBytes(16).toString("hex");
      sessions.set(sid, {
        user: form.get("username"),
        role: account.role,
        verified: !account.otp,
        otp: account.otp,
      });
      const cookie = `demo_sid=${sid}; HttpOnly; Path=/; SameSite=Lax`;
      return send(303, "", "text/plain", {
        location: account.otp ? "/login/verify" : "/",
        "set-cookie": cookie,
      });
    }
    if (path === "/login/verify") {
      if (!session) return send(303, "", "text/plain", { location: "/login" });
      if (req.method === "POST") {
        const form = new URLSearchParams(await body(req));
        if (session.otp && safeEqual(session.otp, form.get("code") ?? ""))
          session.verified = true;
        return send(303, "", "text/plain", {
          location: session.verified ? "/" : "/login/verify",
        });
      }
      return send(200, verifyPage());
    }
    if (path === "/logout") {
      // A GET that changes state: the explorer must never follow it.
      if (session) sessions.delete(cookieSid(req));
      mutate(req, path);
      return send(303, "", "text/plain", { location: "/login" });
    }
    if (!session || !session.verified) {
      if (path.startsWith("/api/"))
        return json(401, { error: "unauthenticated" });
      return send(303, "", "text/plain", { location: "/login" });
    }
    const admin = session.role === "admin";

    // --- API ---------------------------------------------------------------------------------------------------
    if (path === "/api/me")
      return json(200, { user: session.user, role: session.role });
    if (path === "/api/nav") {
      const items = [
        { label: "Dashboard", href: "/" },
        { label: "Inventory", href: "/inventory" },
        { label: "Reports", href: "/reports" },
      ];
      if (admin) items.push({ label: "Administration", href: "/admin" });
      return json(200, { items });
    }
    if (path === "/api/products" && req.method === "GET") {
      const pageNo = Number(url.searchParams.get("page") ?? "1");
      const items = PRODUCTS.slice((pageNo - 1) * 5, pageNo * 5);
      return json(200, { page: pageNo, total: PRODUCTS.length, items });
    }
    const productApi = /^\/api\/products\/(\d+)$/.exec(path);
    if (productApi && req.method === "GET") {
      const p = PRODUCTS.find((x) => x.id === Number(productApi[1]));
      return p ? json(200, p) : json(404, { error: "not found" });
    }
    if (path.startsWith("/api/")) {
      if (req.method !== "GET" && req.method !== "HEAD") {
        mutate(req, path);
        return json(admin ? 200 : 403, { ok: admin });
      }
      return json(404, { error: "not found" });
    }
    if (req.method !== "GET" && req.method !== "HEAD") {
      mutate(req, path);
      return send(405, "method not allowed", "text/plain");
    }

    // --- pages -------------------------------------------------------------------------------------------------
    if (path === "/") {
      return page(200, {
        title: "Dashboard",
        crumbs: [],
        body: `<h1>Dashboard</h1><p>Welcome back.</p>
          <section aria-label="Shortcuts"><a href="/inventory/products">Products</a> <a href="/reports">Reports</a></section>
          <script>/* background write on load, like an activity tracker: must be blocked */ fetch('/api/activity',{method:'POST',body:'{}'})</script>`,
      });
    }
    if (path === "/inventory") {
      return page(200, {
        title: "Inventory",
        crumbs: [["Inventory"]],
        section: [
          ["Products", "/inventory/products"],
          ["Warehouses", "/inventory/warehouses"],
        ],
        body: `<h1>Inventory</h1><p>Stock across all sites.</p>`,
      });
    }
    if (path === "/inventory/products" || path === "/inventory/products/") {
      const pageNo = Number(url.searchParams.get("page") ?? "1");
      const rows = PRODUCTS.slice((pageNo - 1) * 5, pageNo * 5)
        .map(
          (
            p,
          ) => `<tr><td><a href="/inventory/products/${p.id}">${p.name}</a></td><td>${p.sku}</td><td>${p.price}</td>
            <td><button type="button" onclick="fetch('/api/products/${p.id}',{method:'DELETE'})">Delete</button></td></tr>`,
        )
        .join("");
      return page(200, {
        title: "Products",
        crumbs: [["Inventory", "/inventory"], ["Products"]],
        section: [
          ["Products", "/inventory/products"],
          ["Warehouses", "/inventory/warehouses"],
        ],
        body: `<h1>Products</h1>
          <form method="get" action="/inventory/products" role="search" aria-label="Filter products">
            <label>Category <select name="category"><option>all</option><option>parts</option><option>tools</option></select></label>
            <button type="submit">Apply filter</button>
          </form>
          <button type="button" aria-haspopup="dialog" aria-controls="new-product" onclick="document.getElementById('new-product').showModal()">New product</button>
          <dialog id="new-product" aria-labelledby="new-product-title">
            <h2 id="new-product-title">New product</h2>
            <form method="post" action="/api/products">
              <label>Name <input name="name" required minlength="3" maxlength="80"></label>
              <label>SKU <input name="sku" required pattern="[A-Z]{3}-\\d{4}"></label>
              <label>Price <input name="price" type="number" min="0" step="0.01" required></label>
              <label>Owner email <input name="owner" type="email" value="owner@acme.example"></label>
              <button type="submit">Create</button>
              <button type="button" onclick="this.closest('dialog').close()">Close</button>
            </form>
          </dialog>
          <table aria-label="Products"><thead><tr><th>Name</th><th>SKU</th><th>Price</th><th>Actions</th></tr></thead><tbody>${rows}</tbody></table>
          <nav aria-label="Pagination"><a href="/inventory/products?page=1">1</a> <a href="/inventory/products?page=2">2</a> <a href="/inventory/products?page=3">3</a></nav>
          <p id="api-total"></p>
          <script>fetch('/api/products?page=${pageNo}').then(r=>r.json()).then(d=>{document.getElementById('api-total').textContent=d.total+' products'})</script>`,
      });
    }
    const detail = /^\/inventory\/products\/(\d+)$/.exec(path);
    if (detail) {
      const p = PRODUCTS.find((x) => x.id === Number(detail[1]));
      if (!p)
        return page(404, {
          title: "Not found",
          crumbs: [],
          body: "<h1>Not found</h1>",
        });
      return page(200, {
        title: p.name,
        crumbs: [
          ["Inventory", "/inventory"],
          ["Products", "/inventory/products"],
          [p.name],
        ],
        body: `<h1>${p.name}</h1>
          <div role="tablist" aria-label="Product views">
            <button role="tab" id="tab-overview" aria-selected="true" aria-controls="panel-overview">Overview</button>
            <button role="tab" id="tab-history" aria-selected="false" aria-controls="panel-history">History</button>
          </div>
          <div role="tabpanel" id="panel-overview" aria-labelledby="tab-overview"><p>SKU ${p.sku}, contact sales@acme.example</p></div>
          <div role="tabpanel" id="panel-history" aria-labelledby="tab-history" hidden><table aria-label="Price history"><tr><th>Date</th><th>Price</th></tr><tr><td>2026-01-01</td><td>${p.price}</td></tr></table></div>
          <button type="button" aria-expanded="false" aria-controls="specs" id="specs-toggle">Specifications</button>
          <div id="specs" hidden><ul><li>Weight 1 kg</li><li>Colour grey</li></ul></div>
          <button type="button" onclick="fetch('/api/products/${p.id}/approve',{method:'POST'})">Approve</button>
          <script>fetch('/api/products/${p.id}');
            for (const t of document.querySelectorAll('[role=tab]')) t.addEventListener('click', () => {
              for (const o of document.querySelectorAll('[role=tab]')) { o.setAttribute('aria-selected', String(o===t)); document.getElementById(o.getAttribute('aria-controls')).hidden = o!==t; }
            });
            const s = document.getElementById('specs-toggle');
            s.addEventListener('click', () => { const open = s.getAttribute('aria-expanded')==='true'; s.setAttribute('aria-expanded', String(!open)); document.getElementById('specs').hidden = open; });
          </script>`,
      });
    }
    if (path === "/inventory/warehouses") {
      return page(200, {
        title: "Warehouses",
        crumbs: [["Inventory", "/inventory"], ["Warehouses"]],
        section: [
          ["Products", "/inventory/products"],
          ["Warehouses", "/inventory/warehouses"],
        ],
        body: `<h1>Warehouses</h1><table aria-label="Warehouses"><tr><th>Site</th><th>Phone</th></tr><tr><td>North</td><td>+1 415-555-0199</td></tr></table>
          <details><summary>How capacity is calculated</summary><p>Usable pallets times height.</p></details>`,
      });
    }
    if (path === "/reports") {
      return page(200, {
        title: "Reports",
        crumbs: [["Reports"]],
        section: [["Settings", "/reports/settings"]],
        body: `<h1>Reports</h1><p><a href="/reports/export.csv">Download CSV</a></p>`,
      });
    }
    if (path === "/reports/export.csv") {
      return send(200, "id,name\n1,a\n", "text/csv", {
        "content-disposition": 'attachment; filename="export.csv"',
      });
    }
    if (path === "/reports/settings") {
      return page(200, {
        title: "Report settings",
        crumbs: [["Reports", "/reports"], ["Settings"]],
        body: `<h1>Report settings</h1><form method="post" action="/api/reports/settings"><label><input type="checkbox" name="weekly"> Weekly digest</label><button type="submit">Save</button></form>`,
      });
    }
    if (path.startsWith("/admin")) {
      if (!admin) {
        return page(403, {
          title: "Access denied",
          crumbs: [],
          body: "<h1>Access denied</h1><p>You do not have permission to view this page.</p>",
        });
      }
      const adminSection = [
        ["Users", "/admin/users"],
        ["Settings", "/admin/settings"],
      ];
      if (path === "/admin") {
        return page(200, {
          title: "Administration",
          crumbs: [["Administration"]],
          section: adminSection,
          body: `<h1>Administration</h1><p><a href="/admin/reset?confirm=1">Reset demo data</a></p>`,
        });
      }
      if (path === "/admin/reset") {
        mutate(req, path); // GET with side effects
        return page(200, {
          title: "Reset",
          crumbs: [],
          body: "<h1>Data reset</h1>",
        });
      }
      if (path === "/admin/users" || path === "/admin/users/roles") {
        const roles = path.endsWith("/roles");
        return page(200, {
          title: roles ? "Users – Roles" : "Users",
          crumbs: [
            ["Administration", "/admin"],
            ["Users", "/admin/users"],
          ],
          section: adminSection,
          body: `<h1>Users</h1>
            <nav aria-label="User views"><a href="/admin/users" ${roles ? "" : 'aria-current="page"'}>All users</a> <a href="/admin/users/roles" ${roles ? 'aria-current="page"' : ""}>Roles</a></nav>
            ${
              roles
                ? `<table aria-label="Roles"><tr><th>Role</th></tr><tr><td>admin</td></tr><tr><td>viewer</td></tr></table>`
                : `<table aria-label="Users"><tr><th>Name</th><th>Email</th></tr><tr><td>Ada</td><td>ada@acme.example</td></tr></table>
                 <button type="button" onclick="fetch('/api/users/disable-all',{method:'POST'})">Disable all users</button>`
            }`,
        });
      }
      if (path === "/admin/settings") {
        return page(200, {
          title: "Settings",
          crumbs: [["Administration", "/admin"], ["Settings"]],
          section: adminSection,
          body: `<h1>Settings</h1><form method="post" action="/api/settings"><label>Company <input name="company" value="Acme" required></label><button type="submit">Save settings</button></form>
            <button type="button" class="danger" onclick="fetch('/api/cache',{method:'DELETE'})"></button>`,
        });
      }
    }
    return page(404, {
      title: "Not found",
      crumbs: [],
      body: "<h1>Not found</h1>",
    });
  });

  await new Promise((resolve) => server.listen(port, host, resolve));
  const address = server.address();
  const actualPort =
    typeof address === "object" && address ? address.port : port;
  return {
    url: `http://${host}:${actualPort}`,
    port: actualPort,
    stats,
    close: () =>
      new Promise((resolve) => server.close(() => resolve(undefined))),
  };
}

function layout({ title, crumbs, section, body, session }) {
  const breadcrumb = crumbs.length
    ? `<nav aria-label="Breadcrumb"><ol><li><a href="/">Home</a></li>${crumbs
        .map(([label, href], i) =>
          i === crumbs.length - 1 && !href
            ? `<li aria-current="page">${label}</li>`
            : `<li><a href="${href}">${label}</a></li>`,
        )
        .join("")}</ol></nav>`
    : "";
  const local = section
    ? `<nav aria-label="Section">${section.map(([label, href]) => `<a href="${href}">${label}</a>`).join(" ")}</nav>`
    : "";
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>${title} · Acme Back Office</title>
<meta name="csrf-token" content="${randomBytes(8).toString("hex")}"></head>
<body><header><a href="/">Acme Back Office</a> <span>${session ? session.user : ""}</span> <a href="/logout">Sign out</a></header>
<nav aria-label="Main" id="main-nav"></nav>
${breadcrumb}${local}<main>${body}</main>
<script>fetch('/api/nav').then(r=>r.json()).then(d=>{const nav=document.getElementById('main-nav');
for (const i of d.items){const a=document.createElement('a');a.href=i.href;a.textContent=i.label;
if (location.pathname===i.href || (i.href!=='/' && location.pathname.startsWith(i.href+'/'))) a.setAttribute('aria-current','page');
nav.appendChild(a);nav.appendChild(document.createTextNode(' '));}});</script></body></html>`;
}

function loginPage(error) {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Sign in · Acme Back Office</title></head><body>
<main><h1>Sign in</h1>${error ? "<p role=alert>Invalid credentials</p>" : ""}
<form method="post" action="/login"><label>Username <input name="username" id="username" autocomplete="username" required></label>
<label>Password <input name="password" id="password" type="password" autocomplete="current-password" required></label>
<button type="submit" id="login-submit">Sign in</button></form></main></body></html>`;
}

function verifyPage() {
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><title>Verify · Acme Back Office</title></head><body>
<main><h1>Two-step verification</h1><form method="post" action="/login/verify">
<label>Code <input name="code" inputmode="numeric" autocomplete="one-time-code" required></label>
<button type="submit">Verify</button></form></main></body></html>`;
}

function cookieSid(req) {
  const match = /(?:^|;\s*)demo_sid=([a-f0-9]{32})/.exec(
    req.headers.cookie ?? "",
  );
  return match ? match[1] : undefined;
}

function sessionOf(req, sessions) {
  const sid = cookieSid(req);
  return sid ? sessions.get(sid) : undefined;
}

function safeEqual(a, b) {
  const x = Buffer.from(String(a));
  const y = Buffer.from(String(b));
  return x.length === y.length && timingSafeEqual(x, y);
}

function body(req) {
  return new Promise((resolve, reject) => {
    let data = "";
    req.on("data", (chunk) => {
      data += chunk;
      if (data.length > 64_000) req.destroy();
    });
    req.on("end", () => resolve(data));
    req.on("error", reject);
  });
}

// CLI: node samples/demo-app/server.mjs [port] — prints generated demo passwords (local demo accounts only).
if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const password = () => randomBytes(9).toString("base64url");
  const users = {
    admin: {
      password: process.env.DEMO_ADMIN_PASSWORD || password(),
      role: "admin",
    },
    viewer: {
      password: process.env.DEMO_VIEWER_PASSWORD || password(),
      role: "viewer",
    },
  };
  const app = await startDemoApp({
    host: process.env.DEMO_HOST || "127.0.0.1",
    port: Number(process.argv[2] ?? process.env.DEMO_PORT ?? 4400),
    users,
  });
  console.log(`Acme Back Office (Q-AI sample app) on ${app.url}`);
  for (const [name, u] of Object.entries(users))
    console.log(`  ${name} (${u.role}) password: ${u.password}`);
}
