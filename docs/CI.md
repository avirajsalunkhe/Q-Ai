# Running Q-AI tests from CI/CD

A pipeline starts a run of the project's published test repository, waits for it, and fails the build on test
failures. It authenticates with a **project CI token**, never a user account.

## 1. Create a token

Project › **CI tokens** (needs `project.update`): name it after the pipeline and choose an expiry (1–730 days, or
none). The token (`qci_…`) is shown **once**; Q-AI stores only its SHA-256 hash. Store it in the CI system's secret
store (GitHub: repository secret `QAI_CI_TOKEN`; GitLab: masked, protected variable `QAI_CI_TOKEN`). Revoke it in the
same tab. A token can only start and read execution runs of its own project; it is refused by every other API.

## 2. API

All calls send `X-Qai-Ci-Token: <token>`.

| Call | Purpose |
|---|---|
| `POST /api/v1/ci/executions` | Start a run. Body = `ExecutionRequest` (`environmentId`, `selection`, optional `config`, `publicationNumber`). Send an `Idempotency-Key` header (e.g. the pipeline run id) so a retried step never starts two runs. → `202` `ExecutionRunView` |
| `GET /api/v1/ci/executions/{runId}` | Poll the run: `state` (QUEUED, PREPARING, RUNNING, CANCELLING → COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLED), `counts` (final outcomes; `retries` counted separately), `reportState`. |
| `GET /api/v1/ci/executions/{runId}/junit.xml` | JUnit XML of the merged report, available once `reportState` is `READY`. |
| `GET /api/v1/ci/executions/{runId}/gate` | Regression gate (Phase 10) → `CiGateResult`: `finished`, `passed`, measured `passRate`, `failed`, `flaky`, `notRun` and the `reasons` it failed. Optional query parameters: `minPassRate` (percent, default 100), `maxFailed` (default 0), `flakyAsFailure` (default false), `allowNotRun` (default false), `minExecuted` (default 1). `passed` stays false until the run finishes. |

### Callbacks instead of polling (Phase 10)

Send `X-Qai-Callback-Url: https://ci.example.com/hooks/qai` with the start request and Q-AI POSTs the result once the
run finishes: a `WebhookPayload` (notification.schema.json) with `topic: CI_CALLBACK`, `event.runId` and
`event.metadata` (`state`, `counts`, `durationMs`, `trigger`). The URL must pass the project's network policy
(allowed domains; private ranges only if an administrator approved them; never loopback). A rejected URL fails the
start request with `400` before any run starts. Delivery times out after 10 s, follows no redirects, is retried with
backoff (30 s doubling, at most 6 attempts, 4xx other than 408/429 is final) and is then dead-lettered (Notifications ›
Recent deliveries, where it can be replayed).

Each callback is signed: `X-Qai-Timestamp: <unix seconds>` and
`X-Qai-Signature: sha256=<hex HMAC-SHA256(key, timestamp + "." + body)>`, where the key is the **SHA-256 (hex) of
the CI token**, so the receiver needs no second secret:

```sh
key=$(printf %s "$QAI_CI_TOKEN" | sha256sum | cut -d' ' -f1)
expected=$(printf '%s.%s' "$timestamp" "$body" | openssl dgst -sha256 -hmac "$key" | sed 's/^.* //')
[ "sha256=$expected" = "$signature" ] && [ $(( $(date +%s) - timestamp )) -lt 300 ]
```

Project webhooks (Notifications › New webhook) use the same headers, signed with the channel's own secret.

Selections: `{"mode":"SMOKE"}` (cases tagged smoke or priority P0), `{"mode":"REGRESSION"}`, `{"mode":"PROJECT"}`,
`{"mode":"TAGS","tags":["checkout"]}`, `{"mode":"CATEGORY","categories":["api"]}`, `{"mode":"CASES","caseIds":[…]}`,
`{"mode":"MODULES","moduleIds":[…]}`, `{"mode":"SCRIPTS","scriptIds":[…]}`. Every value of `config` is checked
against the administrator's execution limits; a request beyond them is refused with `400`.

The quality gate is evaluated by the server (`/gate`), so every pipeline applies the same arithmetic; the examples
below require a 95 % pass rate, no failures beyond flaky tests, and every selected test to have run.

## GitHub Actions

```yaml
name: q-ai-smoke
on:
  deployment_status:
jobs:
  smoke:
    if: github.event.deployment_status.state == 'success'
    runs-on: ubuntu-latest
    timeout-minutes: 60
    env:
      QAI_URL: ${{ vars.QAI_URL }}                 # e.g. https://qai.example.com
      QAI_ENVIRONMENT_ID: ${{ vars.QAI_ENVIRONMENT_ID }}
      QAI_CI_TOKEN: ${{ secrets.QAI_CI_TOKEN }}
    steps:
      - name: Start the smoke run
        id: start
        run: |
          body='{"environmentId":"'"$QAI_ENVIRONMENT_ID"'","selection":{"mode":"SMOKE"},"config":{"browsers":[{"engine":"CHROMIUM","device":"DESKTOP"}],"retries":1}}'
          run=$(curl -fsS -X POST "$QAI_URL/api/v1/ci/executions" \
            -H "X-Qai-Ci-Token: $QAI_CI_TOKEN" -H "Content-Type: application/json" \
            -H "Idempotency-Key: gh-${{ github.run_id }}-${{ github.run_attempt }}" -d "$body")
          echo "id=$(echo "$run" | jq -r .id)" >> "$GITHUB_OUTPUT"
      - name: Wait for the result
        run: |
          while :; do
            run=$(curl -fsS "$QAI_URL/api/v1/ci/executions/${{ steps.start.outputs.id }}" -H "X-Qai-Ci-Token: $QAI_CI_TOKEN")
            state=$(echo "$run" | jq -r .state); report=$(echo "$run" | jq -r .reportState)
            case "$state" in COMPLETED|PARTIALLY_COMPLETED|FAILED|CANCELLED) [ "$report" != "PENDING" ] && break;; esac
            sleep 15
          done
          curl -fsS "$QAI_URL/api/v1/ci/executions/${{ steps.start.outputs.id }}/junit.xml" \
            -H "X-Qai-Ci-Token: $QAI_CI_TOKEN" -o qai-junit.xml || true
          gate=$(curl -fsS "$QAI_URL/api/v1/ci/executions/${{ steps.start.outputs.id }}/gate?minPassRate=95&maxFailed=0" \
            -H "X-Qai-Ci-Token: $QAI_CI_TOKEN")
          echo "$gate" | jq .
          [ "$(echo "$gate" | jq -r .passed)" = "true" ]
      - uses: actions/upload-artifact@v4
        if: always()
        with: { name: qai-junit, path: qai-junit.xml, if-no-files-found: ignore }
```

## GitLab CI

```yaml
qai-regression:
  stage: test
  image: alpine:3.20
  timeout: 2h
  variables:
    QAI_URL: https://qai.example.com
    QAI_ENVIRONMENT_ID: "<environment uuid>"
  before_script:
    - apk add --no-cache curl jq
  script:
    - |
      body='{"environmentId":"'"$QAI_ENVIRONMENT_ID"'","selection":{"mode":"REGRESSION"},"config":{"browsers":[{"engine":"CHROMIUM","device":"DESKTOP"},{"engine":"FIREFOX","device":"DESKTOP"}],"shards":2,"retries":1}}'
      id=$(curl -fsS -X POST "$QAI_URL/api/v1/ci/executions" -H "X-Qai-Ci-Token: $QAI_CI_TOKEN" \
        -H "Content-Type: application/json" -H "Idempotency-Key: gl-$CI_PIPELINE_ID-$CI_JOB_ID" -d "$body" | jq -r .id)
      while :; do
        run=$(curl -fsS "$QAI_URL/api/v1/ci/executions/$id" -H "X-Qai-Ci-Token: $QAI_CI_TOKEN")
        state=$(echo "$run" | jq -r .state); report=$(echo "$run" | jq -r .reportState)
        case "$state" in COMPLETED|PARTIALLY_COMPLETED|FAILED|CANCELLED) [ "$report" != "PENDING" ] && break;; esac
        sleep 15
      done
      curl -fsS "$QAI_URL/api/v1/ci/executions/$id/junit.xml" -H "X-Qai-Ci-Token: $QAI_CI_TOKEN" -o qai-junit.xml || true
      gate=$(curl -fsS "$QAI_URL/api/v1/ci/executions/$id/gate?minPassRate=95&maxFailed=0" -H "X-Qai-Ci-Token: $QAI_CI_TOKEN")
      echo "$gate" | jq .
      [ "$(echo "$gate" | jq -r .passed)" = "true" ]
  artifacts:
    when: always
    reports:
      junit: qai-junit.xml
```

Both YAML documents parse, but the pipelines were not run in GitHub or GitLab; the API calls they make are
exercised by `scripts/smoke-test.mjs` (start, poll, gate, JUnit), `ExecutionIT` (gate before completion, rejected
callback URL) and `ProductionReadinessIT` (a signed callback delivered to a real HTTP receiver and verified with the
token-derived key). Deployment smoke: trigger the GitHub job on `deployment_status` (above) or a GitLab
`environment`-scoped job after the deploy job, with `{"mode":"SMOKE"}`.
