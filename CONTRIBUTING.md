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

## Conventions

See [AGENTS.md](AGENTS.md) for code conventions, invariants and commit message style.

## Conduct

Be respectful and constructive. A separate CODE_OF_CONDUCT is not added yet.

## Security

Do not open public issues for vulnerabilities; follow [SECURITY.md](SECURITY.md).

## Licensing

Contributions are licensed under Apache-2.0 (inbound = outbound), the same as the project. See [LICENSE](LICENSE).
