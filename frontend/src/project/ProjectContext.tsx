import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { api, errorMessage } from "@/lib/session";
import type { Page, Project } from "@/lib/types";

const KEY = "qai.projectId";

interface ProjectState {
  projects: Project[];
  loading: boolean;
  error: string | null;
  /** The selected project (null when none is selected or the user has no projects). */
  project: Project | null;
  /** The caller's permissions in the selected project (from the server). */
  permissions: ReadonlySet<string>;
  can: (permission: string) => boolean;
  select: (projectId: string | null) => void;
  reload: () => void;
}

const ProjectContext = createContext<ProjectState | null>(null);

/**
 * The project the dashboard pages work on. Only the id is remembered (localStorage); the project list
 * and permissions always come from the server, so a removed membership simply deselects the project.
 */
export function ProjectProvider({ children }: { children: ReactNode }) {
  const [projects, setProjects] = useState<Project[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(() =>
    localStorage.getItem(KEY),
  );
  const [permissions, setPermissions] = useState<ReadonlySet<string>>(
    new Set(),
  );
  const [tick, setTick] = useState(0);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    api
      .get<Page<Project>>("/api/v1/projects?size=100")
      .then((page) => {
        if (cancelled) return;
        setProjects(page.items);
        setError(null);
      })
      .catch((e: unknown) => {
        if (!cancelled) setError(errorMessage(e));
      })
      .finally(() => {
        if (!cancelled) setLoading(false);
      });
    return () => {
      cancelled = true;
    };
  }, [tick]);

  const project = useMemo(() => {
    if (loading) return null;
    return (
      projects.find((p) => p.id === selectedId) ??
      projects.find((p) => p.status === "ACTIVE") ??
      projects[0] ??
      null
    );
  }, [projects, selectedId, loading]);

  useEffect(() => {
    if (!project) {
      setPermissions(new Set());
      return;
    }
    let cancelled = false;
    api
      .get<{ permissions: string[] }>(
        `/api/v1/projects/${project.id}/my-permissions`,
      )
      .then((r) => {
        if (!cancelled) setPermissions(new Set(r.permissions));
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          setPermissions(new Set());
          setError(errorMessage(e));
        }
      });
    return () => {
      cancelled = true;
    };
  }, [project]);

  const select = useCallback((projectId: string | null) => {
    if (projectId) localStorage.setItem(KEY, projectId);
    else localStorage.removeItem(KEY);
    setSelectedId(projectId);
  }, []);

  const value = useMemo<ProjectState>(
    () => ({
      projects,
      loading,
      error,
      project,
      permissions,
      can: (p) => permissions.has(p),
      select,
      reload: () => setTick((t) => t + 1),
    }),
    [projects, loading, error, project, permissions, select],
  );
  return (
    <ProjectContext.Provider value={value}>{children}</ProjectContext.Provider>
  );
}

export function useProject(): ProjectState {
  const ctx = useContext(ProjectContext);
  if (!ctx) throw new Error("useProject must be used inside ProjectProvider");
  return ctx;
}
