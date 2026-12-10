# Benchmarks

Every number here was measured; nothing is extrapolated. Re-run with
`node --env-file=.env scripts/benchmark.mjs [--requests 40] [--concurrency 8] [--out results.json]` against a running
backend (`QAI_BACKEND_URL`). The script signs in as the bootstrap administrator, uses the first project, sends one
uncounted warm-up request per endpoint, then times real HTTP round trips (client-side, including JSON transfer).
Failed and rate-limited (429) responses are counted, never dropped; the default budget (about 290 requests) stays under
the default API rate limit of 300 requests per minute.

## Run of 2026-12-11 (end of Phase 10)

**Setup:** one host-run backend (JDK 21, `scripts\start.ps1`, port 8081) plus both workers. MySQL 8.4 and Redis run in
Docker Desktop on the same machine: Windows 11 (10.0.26300), Intel Core Ultra 7 255H (16 logical CPUs), 31 GB RAM,
Node 26.13. The client ran on the same machine.

**Data:** a development database after the smoke tests: 21 projects, 1,764 project events, 6 execution runs,
126 test results, 177 jobs. These are **small-data** numbers. They show the per-request overhead of the read models,
not their behaviour at production volume.

| Endpoint | Mode | Requests | OK | 429 | Errors | p50 ms | p95 ms | p99 ms | max ms |
|---|---|---|---|---|---|---|---|---|---|
| `/actuator/health` (no auth) | sequential | 40 | 40 | 0 | 0 | 6.5 | 7.4 | 8.2 | 8.2 |
| dashboard overview (7 days) | sequential | 40 | 40 | 0 | 0 | 15.4 | 18.1 | 18.6 | 18.6 |
| analytics trends (30 days) | sequential | 40 | 40 | 0 | 0 | 8.7 | 11.0 | 11.6 | 11.6 |
| analytics insights (30 days) | sequential | 40 | 40 | 0 | 0 | 17.2 | 23.0 | 25.6 | 25.6 |
| event history (100 events) | sequential | 40 | 40 | 0 | 0 | 11.5 | 14.7 | 16.5 | 16.5 |
| notification inbox | sequential | 40 | 40 | 0 | 0 | 16.2 | 17.4 | 20.4 | 20.4 |
| analytics insights, 8 concurrent clients × 5 | concurrent, 224.7 requests/s | 40 | 40 | 0 | 0 | 34.7 | 41.3 | 41.8 | 41.8 |

## What was not measured

- **Large data:** no seeded dataset of production size (for example 10^6 test results) was benchmarked. The insights
  percentiles read at most 20,000 values per series by design. Larger windows are bounded but were not timed.
- **Worker throughput:** test execution and discovery wall-clock times depend on the application under test. The
  Phase 8 and 9 verification records list the observed smoke-run times, but they are not benchmarks.
- **The container stack:** `--profile app` was not timed, because its images were not rebuilt in this phase.
- **Sustained load:** the API rate limiter (300 requests per minute per client by default) caps single-client
  throughput. A load test needs a backend with `QAI_RATE_LIMIT_PER_MINUTE` raised and several clients.
