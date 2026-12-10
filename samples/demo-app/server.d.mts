export interface DemoUser {
  password: string;
  role: "admin" | "viewer";
  /** One-time code required after the password (simulates MFA, which Q-AI never bypasses). */
  otp?: string;
}

export interface DemoStats {
  requests: number;
  logins: number;
  /** Every state-changing request the app received. Discovery must leave this at 0. */
  mutations: number;
  mutationLog: string[];
  paths: string[];
}

export interface DemoApp {
  url: string;
  port: number;
  stats: DemoStats;
  close(): Promise<void>;
}

export function startDemoApp(options: {
  host?: string;
  port?: number;
  users: Record<string, DemoUser>;
}): Promise<DemoApp>;
