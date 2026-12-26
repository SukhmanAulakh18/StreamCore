# ADR-0025: Public release: versioned and signed artifacts, a tested quickstart, a feedback loop and known limitations

## Status
Accepted (2026-12-26). Planned for Phase 10.

## Context
Phases 0 to 9 are done, but nobody outside the project has run StreamCore. The repository has no version tag, no release, no changelog and no published image: the production stack builds its image on the host. The console's `package.json` says 0.3.0 and the Gradle build has no version at all.

The roadmap asks for external testers (5, then 50), a feedback loop and documented known limitations. The PRD's first success measure is that a new user goes from `git clone` to seeing their topics and consumer lag in under 15 minutes, **measured with 5 external testers**. That measure cannot be met by the project itself: only real testers can produce it, and their numbers must not be estimated or simulated.

## Options considered
1. **Announce the repository as it is.** Testers would build from source, report against an unknown commit, and find the limitations one by one.
2. **A versioned release with a quickstart that CI runs, structured feedback and one limitations page (chosen).** Every report names a version; the quickstart cannot rot silently; testers know what is not expected to work before they start.
3. **Add usage telemetry to measure onboarding.** Rejected: StreamCore is self-hosted (ADR-0007) and handles other people's event data. It sends nothing home. Onboarding time comes from what testers report.

## Decision

### M10.1: Versioned, signed release artifacts
- One version for the whole repository, from the Git tag `vMAJOR.MINOR.PATCH` (Semantic Versioning; `0.x` while the API may still change). Gradle reads it from a `version` property, the console's `package.json` and the OpenAPI `info.version` match it, and the control plane reports it on `/api/v1/health` and in the console footer. Untagged builds say `0.1.0-SNAPSHOT`.
- `CHANGELOG.md` in the *Keep a Changelog* format, with the release notes taken from it.
- A `release` workflow that runs only on a `v*` tag pushed by the maintainer: the full CI suite, then multi-arch images (`linux/amd64`, `linux/arm64`, since the AWS environment uses Graviton) pushed to `ghcr.io/sukhmanaulakh18/streamcore-control-plane` by digest, a SLSA build provenance attestation and the CycloneDX SBOM attached to the image, and a GitHub Release with the CLI jar, `SHA256SUMS` and the notes. It uses GitHub's OIDC token: no long-lived signing key.
- The production stack's default image moves from a local build to the released image pinned by digest; building on the host remains possible.
- Tagging and publishing are the maintainer's decision. No workflow creates a tag.

### M10.2: A quickstart that CI runs
- One page, `docs/quickstart.md`, with a single path from `git clone` to the topics and lag of the demo cluster and then of the reader's own cluster, with the expected output after each step and a troubleshooting list.
- A CI job runs the page's command blocks literally, from a clean checkout, and checks the expected results (the console answers, the demo topic and its consumer lag are visible through the API). If the page and the product drift apart, CI fails. The job's wall time is machine time and is never reported as a user's onboarding time.

### M10.3: Feedback loop
- GitHub issue forms: bug report (version, deploy mode, steps, expected and actual), quickstart report (time from `git clone` to seeing topics, where the reader got stuck, environment) and feature request. Blank issues off; security issues go to `SECURITY.md`.
- `CODE_OF_CONDUCT.md` (Contributor Covenant 2.1), `SUPPORT.md`, and a short triage guide: labels, a response target of 3 working days, and the rule that every fixed bug gets a regression test (already in `AGENTS.md`).
- No telemetry, as above.

### M10.4: Known limitations
- `docs/known-limitations.md` collects, in one place, everything the phases recorded as not done or not verified: the experimental engine (not production-ready, not Kafka-compatible, the unexplained fault runs), what was never run on AWS or with a public certificate, missing alert delivery, the five open security review gaps, unmeasured model scores, and so on. Each entry links to the document that records it and says whether it affects testers.
- The README, the quickstart and every release's notes link to it.

### M10.5: Tester rounds
- Round 1: 5 testers; round 2: 50. `docs/testers/README.md` describes how to take part, what to record and what is shared (only what the tester writes in the issue).
- `docs/testers/results.md` publishes results only from real reports, linked to their issues: the onboarding time of each tester, where they got stuck and what changed because of it. No numbers are added before testers report them.
- Fixes found by testers follow the normal rules: a regression test for each bug, docs updated in the same change.

## Consequences
- Every report and image names a version, and an image can be checked against its provenance and SBOM.
- The quickstart is tested on every push, so the most visible document cannot fall behind.
- Phase 10 cannot be closed by code alone: it is done when v0.1.0 is released, 5 tester reports are recorded and the 15-minute measure is reported from them, met or not. Round 2 (50 testers) is iteration and may run past the phase.
- Publishing images under the maintainer's GitHub account is public and hard to take back. It happens only when the maintainer pushes a tag.
