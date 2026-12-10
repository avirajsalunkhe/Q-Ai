import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { Navigate, useLocation } from "react-router-dom";
import { api, session } from "@/lib/session";
import type { AuthToken, User } from "@/lib/types";

type Status = "loading" | "anonymous" | "authenticated";

interface AuthState {
  status: Status;
  user: User | null;
  globalRoles: string[];
  /** Effective global permissions (SUPER_ADMIN: all). Used only to shape the UI. */
  globalPermissions: ReadonlySet<string>;
  hasGlobal: (permission: string) => boolean;
  login: (email: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  setUser: (user: User) => void;
}

const AuthContext = createContext<AuthState | null>(null);

interface MyGlobalPermissions {
  roles: string[];
  permissions: string[];
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const [status, setStatus] = useState<Status>("loading");
  const [token, setToken] = useState<AuthToken | null>(null);
  const [user, setUser] = useState<User | null>(null);
  const [permissions, setPermissions] = useState<ReadonlySet<string>>(
    new Set(),
  );

  const loadPermissions = useCallback(async () => {
    const mine = await api.get<MyGlobalPermissions>("/api/v1/me/permissions");
    setPermissions(new Set(mine.permissions));
  }, []);

  useEffect(
    () =>
      session.subscribe((next) => {
        setToken(next);
        if (next) {
          setUser(next.user);
        } else {
          setUser(null);
          setPermissions(new Set());
          setStatus("anonymous");
        }
      }),
    [],
  );

  // Restore a session from the refresh cookie on first load.
  useEffect(() => {
    let cancelled = false;
    session
      .refresh()
      .then(async (restored) => {
        if (!restored) return;
        await loadPermissions();
        if (!cancelled) setStatus("authenticated");
      })
      .catch(() => {
        if (!cancelled) setStatus("anonymous");
      });
    return () => {
      cancelled = true;
    };
  }, [loadPermissions]);

  const login = useCallback(
    async (email: string, password: string) => {
      await session.login(email, password);
      await loadPermissions();
      setStatus("authenticated");
    },
    [loadPermissions],
  );

  const logout = useCallback(() => session.logout(), []);

  const value = useMemo<AuthState>(
    () => ({
      status,
      user,
      globalRoles: token?.globalRoles ?? [],
      globalPermissions: permissions,
      hasGlobal: (p) => permissions.has(p),
      login,
      logout,
      setUser,
    }),
    [status, user, token, permissions, login, logout],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth must be used inside <AuthProvider>");
  return ctx;
}

/** Route guard: redirects anonymous users to the sign-in page, remembering where they wanted to go. */
export function RequireAuth({ children }: { children: ReactNode }) {
  const { status } = useAuth();
  const location = useLocation();
  if (status === "loading") {
    return <p className="text-muted p-6 text-sm">Loading…</p>;
  }
  if (status === "anonymous") {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }
  return <>{children}</>;
}
