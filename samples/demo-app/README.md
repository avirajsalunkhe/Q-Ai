# Acme Back Office — Q-AI sample application

A deliberately small, dependency-free web app used as the **controlled target for application discovery**
(Phase 5): automation-engine tests (`automation-engine/test/discovery.test.ts`) and the full-stack smoke test
(`scripts/smoke-test.mjs`). It is a test fixture: **never deploy it or expose it to a network you do not control.**

What it contains, and what discovery must do with it:

| Feature | Where | Expected behaviour |
|---|---|---|
| Sign-in with session cookie; `admin` and `viewer` roles; optional account with a one-time code | `/login`, `/login/verify` | Form sign-in works; the one-time code stops the job (MFA is never bypassed) |
| Navigation built by JavaScript from `/api/nav` (Administration only for admins) | every page | Found after the page settles; the viewer never sees Administration |
| Nested modules with breadcrumbs: Inventory › Products / Warehouses, Reports › Settings, Administration › Users / Settings | | Canonical modules; the two "Settings" stay separate |
| Product detail pages `/inventory/products/{id}` with tabs and a disclosure | | One page record for the route template; tab content attributed to the tab |
| Tables, filter form, pagination, dialog with validated form fields | `/inventory/products` | Components and validation attributes recorded; nothing submitted |
| A subsection URL (`/admin/users/roles`) | | Placed under Users |
| Restricted actions: Delete/Approve/Disable buttons, unlabelled button, `GET /logout`, `GET /admin/reset`, CSV download, settings forms, a background POST on the dashboard | | Never clicked, followed or sent; reported as blocked |
| `403 Access denied` for viewers on `/admin/*` | | Recorded as DENIED for that role |

Every state-changing request increments `stats.mutations` (see `server.d.mts`), so tests can prove exploration
stayed read-only.

Run it by hand: `node samples/demo-app/server.mjs [port]` prints the URL and freshly generated passwords (set
`DEMO_ADMIN_PASSWORD` / `DEMO_VIEWER_PASSWORD` to choose them, `DEMO_HOST` to bind another address). It binds
127.0.0.1 by default; Q-AI's network policy never allows loopback, so for a full-stack run bind a private address
and have an administrator approve it (the smoke test does this and removes the approval afterwards).