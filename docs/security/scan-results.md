# Dynamic scan results (M9.5)

Static analysis runs separately: [`codeql.yml`](../../.github/workflows/codeql.yml) runs CodeQL (`security-extended`) on the Java sources (tests excluded) and on the console and e2e TypeScript, for pushes and pull requests to `main` and weekly. Its results are in the repository's Security tab (code scanning); this page does not record them and makes no claim that the analysis is clean.

[`scripts/security-scan.sh`](../../scripts/security-scan.sh) starts the [production stack](../deploy/production.md#security-scan) with test-only internal TLS and throwaway secrets, then runs OWASP ZAP 2.17.1 (image pinned by digest): the baseline (passive) scan of the console, and the active API scan of [openapi.yaml](../api/openapi.yaml) with a personal access token of an owner-created workspace. CI runs it in the `security` job and uploads the HTML and JSON reports.

The script fails on any High finding, on a Medium finding whose rule is not listed with a reason in [`security/zap-rules.tsv`](../../security/zap-rules.tsv), and on a missing response header.

## Scope limits

- The API scan signs in with an access token, so operations that need a console session (accounts, tokens, keys, invitations, members) answer 403 to it. They are covered by tests only ([review](review-2026-12.md)).
- No Kafka is attached. The scan registers one cluster on a host that does not exist, so inspection, replay, lab and diagnostics handlers that need a broker are only reached as far as their validation and error paths.
- Ids other than the workspace and cluster are made-up values. ZAP sends invalid requests on purpose; most answers are 4xx.
- The stack runs under `streamcore.test`, not `localhost`: Java sends no SNI for a name without a dot, so ZAP cannot connect to Caddy as `localhost`.
- The observability profile is not scanned (Grafana and Prometheus listen on loopback only).

## Fixed

| Found by | Problem | Fix | Regression check |
|---|---|---|---|
| API scan (100000, a 500 on `PATCH /workspaces/{ws}`) | A NUL character in a request string reached PostgreSQL, which cannot store it: 500 instead of 400. The same happened for API key names | `ProblemAdvice` answers 400 for that database error | `NulCharacterTest#aNulCharacterInARequestStringIsAValidationErrorNotAServerError` |
| Header checks | No `Permissions-Policy`, `Cross-Origin-Opener-Policy` or `Cross-Origin-Resource-Policy` | `SecurityHeadersFilter` | `ClusterApiTest#securityHeadersAreOnEveryResponse`, scan script |
| Header checks | Errors answered by Caddy itself (413, application down) carried only HSTS | Security headers and `no-store` in the Caddyfile's `handle_errors` | Scan script (the 413 response) |

Already in place and now also checked through Caddy by the script: CSP, `X-Content-Type-Options`, `Referrer-Policy`, HSTS, `Cache-Control: no-store` on API responses, no `Server` or `Via` header.

## Accepted findings

From a local run on 2026-12-25. ZAP's active scan is not deterministic: rules and counts differ between runs. No High or Medium finding appeared in any run.

| Rule | Name | Risk | Instances | Reason |
|---|---|---|---|---|
| 10010 | Cookie No HttpOnly Flag | Low | 3 | `XSRF-TOKEN` must be readable by the console's script; `SC_SESSION` is HttpOnly |
| 40014 | XSS weakness (persistent, JSON response) | Low | 1 | A stored name with markup is returned as data in `application/json` with `nosniff`; the console renders text ([review](review-2026-12.md), T-6) |
| 100001 | Unexpected Content-Type | Low | 5 | The console's static files are served by the same application as the API |
| 10015 | Re-examine Cache-control | Informational | 1 + 5 | `index.html` and health endpoints hold nothing secret |
| 10027 | Suspicious Comments | Informational | 1 | Ordinary words in the minified console bundle |
| 10104 | User Agent Fuzzer | Informational | 5 | Answers differ only in their data |
| 10109 | Modern Web Application | Informational | 1 | The console is a single-page app |
| 10111 | Authentication Request Identified | Informational | 1 | Not a problem |
| 10112 | Session Management Response Identified | Informational | 2 | Not a problem |
| 100000 | Client Error response | Informational | 550 | The API scan sends invalid requests on purpose; a 5xx under this rule is a bug |
