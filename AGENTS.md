# AGENTS.md

Instructions for any coding agent or contributor working on StreamCore.

## Project layout

Today `engine/`, `control-plane/`, `demo-producer/`, `lab/`, `lab-sample/`, `bench/` and `loadgen/` (Gradle modules, Java 21), `console/` (React + Vite, Node 24) and `e2e/` (Playwright) exist, plus `docker-compose.yml`. Other modules are created only when their roadmap phase starts (see `docs/plan/roadmap.md`). The target components, from `docs/architecture/ARCHITECTURE.md`, are: engine, Connect, control plane (Spring Boot), web console (React + Vite, ADR-0015), Lab runner, diagnostics, CLI, and observability/deploy assets.

## Commands

- Build and test everything: `./gradlew build`
- Single test: `./gradlew :engine:test --tests '*Name*'`
- Control plane tests: `./gradlew :control-plane:test` (needs Docker for Testcontainers)
- Run the demo: `./gradlew :engine:run --args="/tmp/streamcore-demo 10000"`
- Lab gate (needs Docker): `./gradlew :lab:test --tests '*LabGateTest*'`; lab CLI: see `docs/lab/README.md`
- Benchmarks: `./gradlew :bench:jmh -Pbench.smoke` (quick check) and `./gradlew :loadgen:smoke`; full runs and publishing rules: `docs/benchmarks/README.md`

## Conventions

- Java 21; package root `io.github.sukhmanaulakh18.streamcore`.
- Compile with `-Xlint:all -Werror`.
- Tests live next to the code in `src/test`, using JUnit 6, AssertJ and jqwik.
- Every bug fix gets a regression test that fails without the fix.
- Dependencies are added only via `gradle/libs.versions.toml` with pinned versions.
- Record major decisions as ADRs in `docs/adr` (next free number: see docs/adr/README.md) before implementing.
- Update docs in the same change as the code.
- Never fabricate performance numbers or user stats. Benchmarks must publish their environment: hardware, OS, JVM flags, flush policy, record size and duration.
- The experimental engine must never be described as production-ready or Kafka-compatible.

## Correctness invariants

- Offsets are monotonic.
- Ordering holds within a partition.
- Durability matches the configured flush policy.
- Integrity is verified with CRC32C.
- Memory use is bounded.
- Tenants are isolated.
- Replay is controlled.
- State is recoverable after a crash.
- Failures are observable.
- Credentials never appear in logs or AI reports.

## Commits and authorship

Every commit, push and PR is authored solely by Sukhmanpreet Singh Aulakh <149754547+SukhmanAulakh18@users.noreply.github.com>. Do not add Co-Authored-By trailers, AI/tool attribution lines, session links, or "Generated with" lines to commit messages or PR descriptions. Make small, focused commits and push regularly. Use imperative subject lines under 72 characters.

## Work roles

Larger changes are split into three roles, which may be people or tools:
- **Lead:** makes the design decisions, writes the implementation spec, reviews the diff and commits.
- **Scout:** read-only. Explores the code, checks dependencies, and runs builds and tests, returning raw output with `path:line` references.
- **Builder:** implements the lead's spec exactly, including tests, and does not commit.

## Security

Report vulnerabilities as described in `SECURITY.md`. Never commit secrets.
