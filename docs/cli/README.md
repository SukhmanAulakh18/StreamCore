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

`login` checks the token against the server, then writes `~/.config/streamcore/config` (mode `0600`) with the `url` and the `token-file` path. The token itself is not copied.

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
| `groups list CLUSTER` | Consumer groups with total lag | viewer |
| `groups lag CLUSTER GROUP` | Lag per partition | viewer |
| `diagnose CLUSTER [--wait] [--timeout SECONDS]` | Start a diagnostic report; with `--wait`, print its findings | operator |
| `diagnostics get CLUSTER REPORT_ID` | Print one report | viewer |
| `replay plan ...` | Plan a replay (dry run) | operator |

Global options: `--output table|json` (JSON has the API's field names), `--verbose` (requests on standard error, `Authorization` redacted), `--help`, `--version`.

### Replays are planned only

`replay plan` computes what a replay would copy and writes nothing to Kafka. The CLI has no command that approves or runs a replay. A production replay needs an admin to type the target topic name (ADR-0019), and that confirmation is meant to come from a person looking at the plan, not from a script; the server also refuses it to access tokens. Approve plans in the console.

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
streamcore groups lag local-compose billing
streamcore diagnose local-compose --wait
streamcore --output json groups list local-compose | jq '.[] | select(.totalLag > 0)'
streamcore replay plan --source-cluster local-compose --source-topic orders --partition 1 --from 0 --to 9 \
  --target-cluster local-compose --target-topic orders-copy
```

## Java client

[`client/`](../../client) is the library the CLI uses (`io.github.sukhmanaulakh18.streamcore.client`): the JDK `HttpClient` and Jackson, no Spring. It is built from source with the repository and is not published to a package registry.

```java
StreamcoreClient api = StreamcoreClient.builder("https://streamcore.example", System.getenv("STREAMCORE_TOKEN")).build();
api.clusters("local").forEach(c -> System.out.println(c.name()));
```

Failures are `StreamcoreApiException` with the HTTP status, the problem code and a message that never contains the token. Other languages can generate a client from [`openapi.yaml`](../api/openapi.yaml); none is maintained here.
