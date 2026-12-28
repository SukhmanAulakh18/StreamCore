# The `streamcore` CLI

A command line client of the control plane (ADR-0024). It signs in with a [personal access token](../control-plane/README.md#personal-access-tokens).

## Install from source

Needs JDK 21.

```sh
./gradlew :cli:installDist
export PATH="$PWD/cli/build/install/streamcore/bin:$PATH"
streamcore --help
```

## Install from a release

Needs Java 21. Download `streamcore-cli-<version>.jar` and `SHA256SUMS` from the GitHub release, then:

```sh
sha256sum --ignore-missing -c SHA256SUMS
java -jar streamcore-cli-<version>.jar --help
```

`streamcore --version` prints the version; include it in bug reports.

## Configure

Create a token in the console (Account, Access tokens) and save it to a file only you can read:

```sh
(umask 077; mkdir -p ~/.config/streamcore; cat > ~/.config/streamcore/token)   # paste, Enter, Ctrl-D
streamcore login --url https://streamcore.example --token-file ~/.config/streamcore/token
```

`login` checks the token against the server, then writes `streamcore/config` under `$XDG_CONFIG_HOME`, or `$HOME/.config` when that is not set (mode `0600`) with the `url` and the `token-file` path. The token itself is not copied.

| Setting | Flag | Environment | Config key |
|---|---|---|---|
| Server URL | `--url` | `STREAMCORE_URL` | `url` |
| Token | `--token-file` | `STREAMCORE_TOKEN` | `token-file` |
| Workspace | `--workspace` | `STREAMCORE_WORKSPACE` | none: the token's workspace |

A flag wins over the environment, and the environment over the config file.

**The token is never a command line argument.** `--token`, and any argument containing `sct_`, is refused with exit code 2, because arguments are kept in shell history and visible to other processes. `@file` arguments are not expanded.

The URL must be `https`. Plain `http` is accepted only for `localhost` and other loopback addresses. Certificates are always verified; there is no option to skip that. For a private certificate authority, give Java a trust store, for example `JAVA_OPTS=-Djavax.net.ssl.trustStore=/path/to/truststore`. Redirects are not followed.

## Commands

`CLUSTER` is a cluster id or name.

| Command | What it does | Least role |
|---|---|---|
| `clusters list` | Clusters | viewer |
| `topics list CLUSTER` | Topics with partition and message counts | viewer |
| `topics describe CLUSTER TOPIC` | Partitions, leaders and offsets | viewer |
| `topics create CLUSTER TOPIC [--partitions N] [--replication-factor N] [--retention-ms MS] [--cleanup-policy P]` | Create a topic on a **sandbox** cluster; a production cluster refuses access tokens | operator |
| `groups list CLUSTER` | Consumer groups with total lag | viewer |
| `groups lag CLUSTER GROUP` | Lag per partition | viewer |
| `diagnose CLUSTER [--wait] [--timeout SECONDS]` | Start a diagnostic report; with `--wait`, print its findings | operator |
| `diagnostics get CLUSTER REPORT_ID` | Print one report | viewer |
| `replay plan ...` | Plan a replay (dry run) | operator |
| `replay list [--state S]` | Replays, newest first; `S` is `planned`, `approved`, `running`, `succeeded`, `failed`, `cancelled`, `rejected` or `expired` | viewer |
| `replay get REPLAY_ID` | One replay | viewer |
| `replay approve REPLAY_ID` | Approve a **sandbox** replay, which queues it to run | operator |
| `replay cancel REPLAY_ID` | Cancel an approved or running replay | operator |

Global options: `--output table|json` (JSON has the API's field names), `--verbose` (requests on standard error, `Authorization` redacted), `--help`, `--version`.

### Approving replays

`replay plan` computes what a replay would copy and writes nothing to Kafka. Approving a plan is what runs it; there is no separate run step.

`replay approve` works for a sandbox target. A **production** replay is approved only in the console: an admin looks at the plan and types the target topic name (ADR-0019), a step meant for a person and not for a script, so the server refuses it to access tokens and API keys (ADR-0024). The CLI sends no confirmation; it prints the server's message and exits with code 1.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | Success |
| 1 | The API refused or failed the request, the server was unreachable, a report failed or did not finish in time |
| 2 | Usage error: wrong arguments, missing URL, a token given as an argument |
| 3 | Authentication or authorisation: no token, 401, or 403 |

## Examples

```sh
streamcore clusters list
streamcore topics describe local-compose orders
streamcore groups lag local-compose billing-service
streamcore diagnose local-compose --wait
streamcore --output json groups list local-compose | jq '.[] | select(.totalLag > 0)'
streamcore replay plan --source-cluster local-compose --source-topic orders --partition 1 --from 0 --to 9 \
  --target-cluster local-compose --target-topic payments
streamcore replay list --state planned
streamcore replay approve 00000000-0000-0000-0000-000000000000   # the id that plan printed
```

## Java client

[`client/`](../../client) is the library the CLI uses (`io.github.sukhmanaulakh18.streamcore.client`): the JDK `HttpClient` and Jackson, no Spring. It is built from source with the repository and is not published to a package registry.

```java
StreamcoreClient api = StreamcoreClient.builder("https://streamcore.example", System.getenv("STREAMCORE_TOKEN")).build();
api.clusters("local").forEach(c -> System.out.println(c.name()));
```

Failures are `StreamcoreApiException` with the HTTP status, the problem code and a message that never contains the token. Other languages can generate a client from [`openapi.yaml`](../api/openapi.yaml); none is maintained here.
