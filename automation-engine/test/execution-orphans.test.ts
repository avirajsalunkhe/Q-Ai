import { spawn } from "node:child_process";
import { rm } from "node:fs/promises";
import path from "node:path";
import { createInterface } from "node:readline";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

const ROOT = path.dirname(path.dirname(fileURLToPath(import.meta.url)));

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (error) {
    // ESRCH: gone. EPERM would mean it exists under another user, which cannot happen for our own children.
    return (error as NodeJS.ErrnoException).code === "EPERM";
  }
}

async function waitUntil(check: () => boolean, ms: number): Promise<boolean> {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    if (check()) return true;
    await new Promise((r) => setTimeout(r, 250));
  }
  return check();
}

describe("process executor after a worker crash", () => {
  it("ends the test runner and its test worker when the automation worker is SIGKILLed", async () => {
    const worker = spawn(
      process.execPath,
      ["--import", "tsx", "test/fixtures/orphan-worker.ts"],
      {
        cwd: ROOT,
        stdio: ["ignore", "pipe", "inherit"],
      },
    );
    let workspace: string | undefined;
    const pids = await new Promise<{ testWorker: number; runner: number }>(
      (resolve, reject) => {
        const timer = setTimeout(
          () => reject(new Error("the slow test never started")),
          90_000,
        );
        const lines = createInterface({ input: worker.stdout! });
        lines.on("line", (line) => {
          if (line.startsWith("WORKSPACE ")) workspace = line.slice(10);
          if (line.startsWith("PIDS ")) {
            clearTimeout(timer);
            resolve(
              JSON.parse(line.slice(5)) as {
                testWorker: number;
                runner: number;
              },
            );
          }
        });
        worker.on("exit", (code) =>
          reject(new Error(`worker exited early (${code})`)),
        );
      },
    );
    try {
      expect(alive(pids.runner)).toBe(true);
      expect(alive(pids.testWorker)).toBe(true);

      worker.kill("SIGKILL"); // no cleanup handlers run in the worker

      expect(
        await waitUntil(
          () => !alive(pids.runner) && !alive(pids.testWorker),
          20_000,
        ),
      ).toBe(true);
    } finally {
      for (const pid of [pids.runner, pids.testWorker])
        if (alive(pid)) process.kill(pid, "SIGKILL");
      if (workspace)
        await rm(workspace, {
          recursive: true,
          force: true,
          maxRetries: 5,
          retryDelay: 200,
        });
    }
  }, 150_000);
});
