// Stand-in automation worker for execution-orphans.test.ts: runs one slow Playwright test through the real
// LocalProcessExecutor and forwards the spec's "PIDS" line (test-worker pid and runner pid). The test then
// SIGKILLs this process. Run with: node --import tsx test/fixtures/orphan-worker.ts
import { writeFile } from "node:fs/promises";
import path from "node:path";
import { LocalProcessExecutor } from "../../src/execution/executor.js";
import {
  createWorkspace,
  writeSupportFiles,
} from "../../src/execution/workspace.js";

const ws = await createWorkspace("orphan-check");
await writeSupportFiles(ws);
const config = {
  testDir: ".",
  timeout: 300_000,
  workers: 1,
  reporter: "line",
  outputDir: path.join(ws.out, "results"),
  use: { headless: true },
};
await writeFile(
  path.join(ws.repo, "playwright.config.mjs"),
  `export default ${JSON.stringify(config)};\n`,
);
await writeFile(
  path.join(ws.repo, "package.json"),
  JSON.stringify({ name: "orphan-check", private: true }),
);
await writeFile(
  path.join(ws.repo, "slow.spec.cjs"),
  "const { test } = require('@playwright/test');\n" +
    "test('slow', async ({ page }) => {\n" +
    "  await page.setContent('<p>orphan check</p>');\n" +
    "  console.log('PIDS ' + JSON.stringify({ testWorker: process.pid, runner: process.ppid }));\n" +
    "  await page.waitForTimeout(240_000);\n" +
    "});\n",
);
console.log(`WORKSPACE ${ws.root}`);
const ex = new LocalProcessExecutor(ws);
await ex.run({
  args: [
    `${ex.paths.nodeModules}/@playwright/test/cli.js`,
    "test",
    "--config",
    "playwright.config.mjs",
  ],
  env: { NODE_PATH: ex.paths.nodeModules },
  timeoutMs: 600_000,
  onLine: (line) => {
    if (line.startsWith("PIDS ")) console.log(line);
  },
});
