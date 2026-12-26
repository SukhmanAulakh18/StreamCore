# Contributing to StreamCore

Thanks for helping. StreamCore is experimental, so correctness and honesty matter more than speed.

## Set up

Follow [docs/setup.md](docs/setup.md). You need JDK 21 and Git; Gradle comes from the wrapper.

## Workflow

1. Create a branch from `main`.
2. Make small, focused changes. Prefer several small PRs over one large one.
3. Run `./gradlew build` before pushing. It must pass.
4. Open a pull request describing what changed and why.

## Tests and docs

- Code changes need tests. A bug fix needs a regression test that fails without the fix.
- Update the relevant docs in the same change.
- Never add made-up performance numbers; benchmarks must state their environment.

## Decisions (ADRs)

Significant design decisions are recorded as ADRs in [docs/adr](docs/adr/README.md) before implementation. Copy the format of an existing ADR and use the next free number.

## Commands

| Task | Command |
|---|---|
| Build and test everything | `./gradlew build` |
| One test class | `./gradlew :engine:test --tests '*Name*'` |
| Control plane tests (Docker required) | `./gradlew :control-plane:test` |
| Console | `cd console && npm ci && npm test && npm run build` |
| Engine demo | `./gradlew :engine:run --args="/tmp/streamcore-demo 10000"` |
| Lab gate (Docker required) | `./gradlew :lab:test --tests '*LabGateTest*'` |
| Benchmark smoke runs | `./gradlew :bench:jmh -Pbench.smoke` and `./gradlew :loadgen:smoke` |

Full benchmark runs and the rules for publishing results are in [docs/benchmarks/README.md](docs/benchmarks/README.md).

## Code conventions

- Java 21, package root `io.github.sukhmanaulakh18.streamcore`, compiled with `-Xlint:all -Werror`.
- Tests sit next to the code in `src/test` and use JUnit and AssertJ; property tests are JUnit tests over seeded random inputs (rerun a failure with `-Dtests.seed=<n>`).
- Dependencies are added only through `gradle/libs.versions.toml`, with pinned versions.
- The experimental engine is never described as production-ready or Kafka-compatible.

## Correctness invariants

Changes must preserve these. Each one is covered by tests.

- Offsets are monotonic, and ordering holds within a partition.
- Durability matches the configured flush policy, and integrity is verified with CRC32C.
- Memory use is bounded.
- Tenants are isolated.
- Replay is controlled.
- State is recoverable after a crash.
- Failures are observable.
- Credentials never appear in logs or reports.

## Commit messages

Imperative subject under 72 characters ("Add chunked segment reads"), a blank line, then a body that explains why when the subject alone does not. One logical change per commit.

## Conduct

Be respectful and constructive. The [Code of Conduct](CODE_OF_CONDUCT.md) applies.

## Issues and support

Where to ask and what to include is in [SUPPORT.md](SUPPORT.md). How issues are handled is in the [triage guide](docs/triage.md).

## Security

Do not open public issues for vulnerabilities; follow [SECURITY.md](SECURITY.md).

## Licensing

Contributions are licensed under Apache-2.0 (inbound = outbound), the same as the project. See [LICENSE](LICENSE).
