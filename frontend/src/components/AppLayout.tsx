import type { ReactNode } from "react";
import { LogOut } from "lucide-react";
import { NavLink, Outlet, useNavigate } from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { Button } from "@/components/ui/button";
import { NAV_ITEMS, visibleItems } from "@/lib/navigation";
import { cn } from "@/lib/utils";

/** Signed-in shell: navigation filtered by the user's global permissions. */
export function AppLayout() {
  const { user, globalRoles, globalPermissions, logout } = useAuth();
  const navigate = useNavigate();
  const items = visibleItems(NAV_ITEMS, globalPermissions);

  async function signOut() {
    await logout();
    navigate("/login", { replace: true });
  }

  return (
    <div className="flex min-h-screen">
      <aside className="w-56 shrink-0 border-r border-border bg-card p-4">
        <p className="mb-6 text-lg font-bold">Q-AI</p>
        <nav aria-label="Main" className="space-y-1">
          {items.map((item) => (
            <NavLink
              key={item.to}
              to={item.to}
              className={({ isActive }) =>
                cn(
                  "block rounded-md px-3 py-2 text-sm",
                  isActive
                    ? "bg-primary/10 font-semibold text-primary"
                    : "hover:bg-border/60",
                )
              }
            >
              {item.label}
            </NavLink>
          ))}
        </nav>
      </aside>
      <div className="flex-1">
        <header className="flex items-center justify-end gap-3 border-b border-border bg-card px-6 py-3 text-sm">
          <span>
            {user?.displayName}
            {globalRoles.length > 0 && (
              <span className="text-muted"> · {globalRoles.join(", ")}</span>
            )}
          </span>
          <Button variant="outline" size="sm" onClick={() => void signOut()}>
            <LogOut className="size-4" aria-hidden /> Sign out
          </Button>
        </header>
        <main className="mx-auto max-w-6xl p-6">
          <Outlet />
        </main>
      </div>
    </div>
  );
}

export function PageTitle({
  title,
  children,
}: {
  title: string;
  children?: ReactNode;
}) {
  return (
    <div className="mb-4 flex items-center justify-between gap-2">
      <h1 className="text-xl font-semibold">{title}</h1>
      {children}
    </div>
  );
}
