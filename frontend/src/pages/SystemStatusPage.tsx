import { useCallback, useEffect, useState } from "react";
import { Activity, RefreshCw, Server } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import {
  fetchHealth,
  fetchSystemInfo,
  subscribeSystemStream,
  type Heartbeat,
  type SystemInfo,
} from "@/lib/api";
import { summarizeHealth, toneFor, type HealthSummary } from "@/lib/health";

export function SystemStatusPage() {
  const [info, setInfo] = useState<SystemInfo | null>(null);
  const [health, setHealth] = useState<HealthSummary | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [streamConnected, setStreamConnected] = useState(false);
  const [lastHeartbeat, setLastHeartbeat] = useState<Heartbeat | null>(null);

  const refresh = useCallback(async (signal?: AbortSignal) => {
    try {
      const [systemInfo, healthBody] = await Promise.all([
        fetchSystemInfo(signal),
        fetchHealth(signal),
      ]);
      setInfo(systemInfo);
      setHealth(summarizeHealth(healthBody));
      setError(null);
    } catch (e) {
      if (signal?.aborted) return;
      setError(e instanceof Error ? e.message : "Backend unreachable");
      setHealth(null);
    }
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    void refresh(controller.signal);
    return () => controller.abort();
  }, [refresh]);

  useEffect(
    () => subscribeSystemStream(setLastHeartbeat, setStreamConnected),
    [],
  );

  return (
    <main className="mx-auto max-w-4xl space-y-6 p-6">
      <header className="flex items-center justify-between">
        <div>
          <h1 className="text-2xl font-bold">Q-AI</h1>
          <p className="text-muted text-sm">
            AI-powered QA automation platform · system status
          </p>
        </div>
        <Button variant="outline" size="sm" onClick={() => void refresh()}>
          <RefreshCw className="size-4" aria-hidden /> Refresh
        </Button>
      </header>

      {error && (
        <div
          role="alert"
          className="rounded-md border border-danger/30 bg-danger/5 p-3 text-sm text-danger"
        >
          {error}
        </div>
      )}

      <div className="grid gap-4 md:grid-cols-2">
        <Card>
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <Server className="size-4" aria-hidden /> Backend
            </CardTitle>
            <Badge tone={toneFor(health?.status ?? "UNKNOWN")}>
              {health?.status ?? "UNKNOWN"}
            </Badge>
          </CardHeader>
          <CardContent className="space-y-1">
            <p>Version: {info?.version ?? "–"}</p>
            <p>Contracts: {info?.contractVersion ?? "–"}</p>
            <p>Server time: {info?.serverTime ?? "–"}</p>
          </CardContent>
        </Card>

        <Card>
          <CardHeader>
            <CardTitle className="flex items-center gap-2">
              <Activity className="size-4" aria-hidden /> Live stream (SSE)
            </CardTitle>
            <Badge tone={streamConnected ? "success" : "warning"}>
              {streamConnected ? "CONNECTED" : "RECONNECTING"}
            </Badge>
          </CardHeader>
          <CardContent>
            <p>Last heartbeat: {lastHeartbeat?.serverTime ?? "–"}</p>
          </CardContent>
        </Card>
      </div>

      <Card>
        <CardHeader>
          <CardTitle>Dependencies</CardTitle>
        </CardHeader>
        <CardContent>
          {health && health.components.length > 0 ? (
            <ul className="divide-y divide-border">
              {health.components.map((c) => (
                <li
                  key={c.name}
                  className="flex items-center justify-between py-2"
                >
                  <span>{c.name}</span>
                  <Badge tone={toneFor(c.status)}>{c.status}</Badge>
                </li>
              ))}
            </ul>
          ) : (
            <p className="text-muted">
              Component details are only exposed by the dev profile.
            </p>
          )}
        </CardContent>
      </Card>
    </main>
  );
}
