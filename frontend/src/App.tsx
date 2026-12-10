import { BrowserRouter, Link, Route, Routes } from "react-router-dom";
import { SystemStatusPage } from "@/pages/SystemStatusPage";

function NotFoundPage() {
  return (
    <main className="mx-auto max-w-4xl p-6">
      <h1 className="text-xl font-semibold">Page not found</h1>
      <Link className="text-primary underline" to="/">
        Back to system status
      </Link>
    </main>
  );
}

/** Phase 1 shell: only the system status route. Feature routes are added per phase. */
export function App() {
  return (
    <BrowserRouter>
      <Routes>
        <Route path="/" element={<SystemStatusPage />} />
        <Route path="*" element={<NotFoundPage />} />
      </Routes>
    </BrowserRouter>
  );
}
