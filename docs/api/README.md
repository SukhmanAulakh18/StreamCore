# API reference

The contract is [`openapi.yaml`](openapi.yaml). `ApiContractTest` checks that it matches the control plane's routes and minimum roles.

## Build the HTML reference

```sh
./scripts/build-api-docs.sh            # writes build/api-docs/index.html
./scripts/build-api-docs.sh /tmp/api.html
```

It needs Node 22.13 or newer. The script lints the contract with Redocly CLI (rules in [`../../redocly.yaml`](../../redocly.yaml)), bundles it to JSON, and renders it with [`scripts/render-api-docs.mjs`](../../scripts/render-api-docs.mjs). The Redocly version is pinned in the script; `npx` downloads it from the npm registry on first use.

Open the file in any browser. It is one static page with no JavaScript, and its Content-Security-Policy blocks every remote resource, so viewing it contacts no third party. `redocly build-docs` was not used for this reason: the page it writes loads its renderer from a CDN.

The HTML is generated and is not committed.

## Lint warnings

`operation-4xx-response` warns on `GET /health/live`, `GET /health/ready` and `GET /api/v1/auth/setup`. They take no input and need no credentials, so they have no 4xx answer to document.

## Using the API from a script

Create a [personal access token](../control-plane/README.md#personal-access-tokens) and send it as `Authorization: Bearer sct_...`, or use the [`streamcore` CLI](../cli/README.md) or the Java client in [`client/`](../../client).
