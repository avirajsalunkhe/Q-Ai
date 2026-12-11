# Runtime evidence: no test runner or browser outlives a killed automation worker

Recorded: 2026-12-11 11:42 (IST)
Commit: 2c50fce plus the uncommitted executor fix (`automation-engine/src/execution/executor.ts`, parent watch)
Environment: Windows 11 Pro 10.0.26300, Node 26.13.1, Docker 29.9.3, Linux check in `mcr.microsoft.com/playwright:v1.65.2-noble` (Node 26.14.0)
Requirement: Phase 10 item 7, "workspace and orphaned-browser cleanup"; Phase 8 worker recovery.

## Method

A stand-in automation worker runs one slow Playwright test (`page.waitForTimeout(240000)` after opening a page)
through the real `LocalProcessExecutor` (Node permission model on, the same arguments as `execution.run`). Once the
page is open, the worker is killed without any chance to clean up (Windows `Stop-Process -Force` = TerminateProcess;
Linux `kill -9`). The process tree recorded before the kill is checked 10–15 s later.

Harness: `automation-engine/test/fixtures/orphan-worker.ts` (same steps as the scratch harness used for the Linux run).

## Results

| Platform | Executor code | Processes under the worker before the kill | Still running after the kill |
|---|---|---|---|
| Windows 11 | before the fix | runner, test worker, conhost, 4× chrome-headless-shell (7) | 0 |
| Linux (Playwright image) | before the fix | runner, test worker, 6× chrome-headless-shell (8) | **8** (runner re-parented to PID 1, still testing) |
| Linux (Playwright image) | after the fix | runner, test worker, 6× chrome-headless-shell (8) | 0 |

Pool browsers (`chromium.launch` in the worker itself, as `BrowserPool` does): 4 browser processes before a
`Stop-Process -Force` of their Node parent, 0 five seconds later (Windows), because Playwright's pipe closes.

Linux output before the fix (`ps -eo pid,ppid,pgid,comm`, 15 s after SIGKILL of the worker, PID 9):

```
     44       1      44 node-MainThread      <- playwright test runner, orphaned
     65      44      44 node-MainThread      <- test worker
     84      65      84 chrome-headless      (+5 more chrome-headless processes)
```

Linux output after the fix: `LEFT=0`.

## Cause and fix

The process executor starts the runner `detached` on POSIX (its own process group, so a stop can kill the whole
tree) with stdin ignored, so nothing tied the runner's lifetime to the worker. The runner now gets a stdin pipe from
the worker and a preloaded parent watch (`--import qai/parent-watch.mjs`): EOF on stdin (the worker is gone) kills the
runner's process group; the browsers exit when their pipe to the test worker closes. Regression test:
`automation-engine/test/execution-orphans.test.ts` (SIGKILLs a real worker process and requires the runner and test
worker to be gone within 20 s).

RESULT: PASS
