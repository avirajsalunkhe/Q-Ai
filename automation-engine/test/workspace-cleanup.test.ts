import { mkdir, mkdtemp, rm, utimes, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import {
  STALE_WORKSPACE_MS,
  sweepStaleWorkspaces,
} from "../src/execution/workspace.js";

describe("stale workspace sweep", () => {
  const roots: string[] = [];
  afterEach(async () => {
    for (const r of roots.splice(0))
      await rm(r, { recursive: true, force: true });
  });

  it("removes only workspaces older than the limit and leaves files and fresh ones", async () => {
    const root = await mkdtemp(path.join(os.tmpdir(), "qai-ws-sweep-"));
    roots.push(root);
    const now = Date.now();
    const old = path.join(root, "run-old");
    const fresh = path.join(root, "run-fresh");
    await mkdir(path.join(old, "repo"), { recursive: true });
    await mkdir(fresh);
    await writeFile(path.join(root, "note.txt"), "x");
    const past = new Date(now - STALE_WORKSPACE_MS - 60_000);
    await utimes(old, past, past);
    await utimes(path.join(root, "note.txt"), past, past);

    expect(await sweepStaleWorkspaces(root, STALE_WORKSPACE_MS, now)).toBe(1);
    expect(existsSync(old)).toBe(false);
    expect(existsSync(fresh)).toBe(true);
    expect(existsSync(path.join(root, "note.txt"))).toBe(true);
  });

  it("does nothing when the root does not exist", async () => {
    expect(
      await sweepStaleWorkspaces(
        path.join(os.tmpdir(), "qai-ws-missing-" + Date.now()),
      ),
    ).toBe(0);
  });
});
