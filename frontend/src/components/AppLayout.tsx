import { useEffect, useState, type ReactNode } from "react";
import {
  Activity,
  Bot,
  CalendarClock,
  ChartLine,
  CirclePlay,
  FileChartColumn,
  FlaskConical,
  FolderKanban,
  History,
  LayoutDashboard,
  Library,
  ListTree,
  LogOut,
  Menu,
  Monitor,
  Moon,
  Plug,
  ScrollText,
  Settings,
  Shield,
  Sparkles,
  Sun,
  X,
  type LucideIcon,
} from "lucide-react";
import {
  Link,
  NavLink,
  Outlet,
  useLocation,
  useNavigate,
} from "react-router-dom";
import { useAuth } from "@/auth/AuthContext";
import { Button } from "@/components/ui/button";
import { NAV_SECTIONS, visibleSections } from "@/lib/navigation";
import { saveTheme, storedTheme, type ThemeChoice } from "@/lib/theme";
import { cn } from "@/lib/utils";
import { useProject } from "@/project/ProjectContext";

const ICONS: Record<string, LucideIcon> = {
  "/": LayoutDashboard,
  "/studio": Sparkles,
  "/projects": FolderKanban,
  "/explorer": ListTree,
  "/test-cases": FlaskConical,
  "/repository": Library,
  "/execution": CirclePlay,
  "/history": History,
  "/reports": FileChartColumn,
  "/logs": ScrollText,
  "/agents": Bot,
  "/schedules": CalendarClock,
  "/analytics": ChartLine,
  "/integrations": Plug,
  "/settings": Settings,
  "/admin": Shield,
};

const THEMES: { value: ThemeChoice; label: string; icon: LucideIcon }[] = [
  { value: "light", label: "Light theme", icon: Sun },
  { value: "dark", label: "Dark theme", icon: Moon },
  { value: "system", label: "Follow system theme", icon: Monitor },
];

function ThemeSwitch() {
  const [theme, setTheme] = useState<ThemeChoice>(() => storedTheme());
  return (
    <div
      role="radiogroup"
      aria-label="Theme"
      className="flex rounded-md border border-border p-0.5"
    >
      {THEMES.map((t) => (
        <button
          key={t.value}
          type="button"
          role="radio"
          aria-checked={theme === t.value}
          aria-label={t.label}
          title={t.label}
          onClick={() => {
            setTheme(t.value);
            saveTheme(t.value);
          }}
          className={cn(
            "rounded p-1 text-muted hover:text-foreground focus-visible:outline-2 focus-visible:outline-primary",
            theme === t.value && "bg-border/70 text-foreground",
          )}
        >
          <t.icon className="size-4" aria-hidden />
        </button>
      ))}
    </div>
  );
}

function ProjectSelector() {
  const { projects, project, select, loading } = useProject();
  if (loading)
    return <span className="text-xs text-muted">Loading projects…</span>;
  if (projects.length === 0)
    return (
      <Link to="/projects" className="text-xs text-primary underline">
        No projects yet
      </Link>
    );
  return (
    <label className="flex min-w-0 items-center gap-2 text-sm">
      <span className="sr-only sm:not-sr-only sm:text-xs sm:text-muted">
        Project
      </span>
      <select
        value={project?.id ?? ""}
        onChange={(e) => select(e.target.value || null)}
        className="h-8 max-w-[14rem] min-w-0 truncate rounded-md border border-border bg-card px-2 text-sm focus-visible:outline-2 focus-visible:outline-primary"
      >
        {projects.map((p) => (
          <option key={p.id} value={p.id}>
            {p.name}
            {p.status !== "ACTIVE" ? ` (${p.status.toLowerCase()})` : ""}
          </option>
        ))}
      </select>
    </label>
  );
}

/** Signed-in shell: sidebar (drawer on small screens) filtered by global and selected-project permissions. */
export function AppLayout() {
  const { user, globalRoles, globalPermissions, logout } = useAuth();
  const { project, permissions } = useProject();
  const navigate = useNavigate();
  const location = useLocation();
  const [open, setOpen] = useState(false);
  const sections = visibleSections(
    NAV_SECTIONS,
    globalPermissions,
    project ? permissions : null,
  );

  useEffect(() => setOpen(false), [location.pathname]);
  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && setOpen(false);
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open]);

  async function signOut() {
    await logout();
    navigate("/login", { replace: true });
  }

  return (
    <div className="flex min-h-screen">
      <a
        href="#main"
        className="sr-only focus:not-sr-only focus:fixed focus:top-2 focus:left-2 focus:z-50 focus:rounded focus:bg-card focus:p-2"
      >
        Skip to content
      </a>
      {open && (
        <div
          aria-hidden
          className="fixed inset-0 z-30 bg-black/40 lg:hidden"
          onClick={() => setOpen(false)}
        />
      )}
      <aside
        id="sidebar"
        className={cn(
          "fixed inset-y-0 left-0 z-40 flex w-60 flex-col border-r border-border bg-card transition-transform lg:sticky lg:top-0 lg:h-screen lg:translate-x-0",
          open ? "translate-x-0" : "-translate-x-full",
        )}
      >
        <div className="flex items-center justify-between px-4 py-4">
          <Link to="/" className="text-lg font-bold">
            Q-AI
          </Link>
          <Button
            variant="ghost"
            size="sm"
            className="lg:hidden"
            aria-label="Close navigation"
            onClick={() => setOpen(false)}
          >
            <X className="size-4" aria-hidden />
          </Button>
        </div>
        <nav
          aria-label="Main"
          className="flex-1 space-y-0.5 overflow-y-auto px-2 pb-4"
        >
          {sections.map((s) => {
            const Icon = ICONS[s.to] ?? Activity;
            return (
              <NavLink
                key={s.to}
                to={s.to}
                end={s.to === "/"}
                className={({ isActive }) =>
                  cn(
                    "flex items-center gap-2 rounded-md px-3 py-2 text-sm focus-visible:outline-2 focus-visible:outline-primary",
                    isActive
                      ? "bg-primary/10 font-semibold text-primary"
                      : "hover:bg-border/60",
                  )
                }
              >
                <Icon className="size-4 shrink-0" aria-hidden />
                {s.label}
              </NavLink>
            );
          })}
          {!project && (
            <p className="px-3 pt-3 text-xs text-muted">
              Select or create a project to see its sections.
            </p>
          )}
        </nav>
      </aside>
      <div className="flex min-w-0 flex-1 flex-col">
        <header className="sticky top-0 z-20 flex items-center gap-3 border-b border-border bg-card/95 px-4 py-2.5 text-sm backdrop-blur lg:px-6">
          <Button
            variant="ghost"
            size="sm"
            className="lg:hidden"
            aria-label="Open navigation"
            aria-controls="sidebar"
            aria-expanded={open}
            onClick={() => setOpen(true)}
          >
            <Menu className="size-4" aria-hidden />
          </Button>
          <ProjectSelector />
          <div className="ml-auto flex items-center gap-3">
            <ThemeSwitch />
            <Link
              to="/account"
              className="hidden truncate hover:underline md:inline"
            >
              {user?.displayName}
              {globalRoles.length > 0 && (
                <span className="text-muted"> · {globalRoles.join(", ")}</span>
              )}
            </Link>
            <Button variant="outline" size="sm" onClick={() => void signOut()}>
              <LogOut className="size-4" aria-hidden />
              <span className="hidden sm:inline">Sign out</span>
            </Button>
          </div>
        </header>
        <main
          id="main"
          tabIndex={-1}
          className="mx-auto w-full max-w-7xl flex-1 p-4 lg:p-6"
        >
          <Outlet />
        </main>
      </div>
    </div>
  );
}

export function PageTitle({
  title,
  description,
  children,
}: {
  title: string;
  description?: ReactNode;
  children?: ReactNode;
}) {
  return (
    <div className="mb-5 flex flex-wrap items-start justify-between gap-3">
      <div className="min-w-0">
        <h1 className="text-xl font-semibold">{title}</h1>
        {description && (
          <p className="mt-0.5 text-sm text-muted">{description}</p>
        )}
      </div>
      {children && (
        <div className="flex flex-wrap items-center gap-2">{children}</div>
      )}
    </div>
  );
}
