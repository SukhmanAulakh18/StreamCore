# Releasing

The maintainer's checklist (ADR-0025). A release is public and hard to take back: images and attestations stay published. Nothing creates a tag automatically.

One version covers the repository. The tag is `vMAJOR.MINOR.PATCH`; a suffix such as `v0.2.0-rc.1` marks a pre-release.

## Before the first release

- The repository must be public (artifact attestations are not available to private repositories of a personal account).

## Checklist

1. `main` is green in CI and up to date locally.
2. **Changelog.** In [`CHANGELOG.md`](../CHANGELOG.md), move the `[Unreleased]` entries into a `## [X.Y.Z] - YYYY-MM-DD` section (for 0.1.0: replace `unreleased` with the date) and update the links at the bottom. The release notes are this section; use absolute links in it, because relative ones do not work on the release page.
3. **Version.** Set it in all places:
   - `gradle.properties`: `version=X.Y.Z-SNAPSHOT` (the workflow passes `-Pversion=X.Y.Z` itself);
   - `console/`: `npm version X.Y.Z --no-git-tag-version` (updates `package.json` and `package-lock.json`);
   - `docs/api/openapi.yaml`: `info.version: X.Y.Z`.
4. **Check.** `scripts/check-version.sh X.Y.Z` and `scripts/release-notes.sh X.Y.Z`.
5. Commit, push to `main` and wait for CI to pass on that commit. The release refuses a commit without a successful CI run.
6. **Tag and push** the tag, only when you mean to publish:
   ```sh
   git tag -s vX.Y.Z -m "StreamCore X.Y.Z"    # or -a without a signing key
   git push origin vX.Y.Z
   ```
   Without Git: on GitHub, open **Releases**, then **Draft a new release**. Type `vX.Y.Z` as the tag and pick **Create new tag on publish**, target `main` (it must be the commit CI passed on), and choose **Publish release**. The new tag starts the workflow, which then adds the files and notes to that release.
7. **After the first release only:** the new packages on ghcr.io (`streamcore-control-plane` and, from the first release that publishes it, `streamcore-demo-producer`) are private. In each package's settings on GitHub, make it public and check that it is linked to the repository. The [public demo](runbooks/public-demo.md) pulls both without signing in.
8. Verify it as below, then set `gradle.properties` to the next `-SNAPSHOT` version.

## Upgrades

[`scripts/upgrade-check.sh`](../scripts/upgrade-check.sh) (CI job `upgrade`) starts the control plane of an older commit with the dev Compose file, creates a user, a workspace, clusters, an API key, an access token and audit entries, then starts the new control plane on the same PostgreSQL volume. It checks that the migrations apply, readiness is up, login and both credentials still work, the seeded records are listed and the audit chain verifies.

The older version is the newest `v*` tag that does not contain the commit under test, and commit `b940b03` while there is no tag: once `v0.1.0` is tagged, it becomes the base. `UPGRADE_FROM=<ref>` overrides it.

It covers the dev Compose stack with one instance, not rolling upgrades, downgrades, the production Compose file or Kafka data.

## What the workflow does

[`release.yml`](../.github/workflows/release.yml) runs on the pushed tag:

1. **verify:** checks the versions and the changelog section, that CI passed on the commit, lints the workflows and release scripts, runs the console tests and `./gradlew build`, and produces `streamcore-cli-X.Y.Z.jar`, the CycloneDX SBOM of the control plane jar and `SHA256SUMS`.
2. **image:** builds `linux/amd64` and `linux/arm64` images, pushes `ghcr.io/sukhmanaulakh18/streamcore-control-plane:X.Y.Z`, and attests the build provenance and the SBOM for the image digest, signed with the workflow's OIDC identity (no stored signing key). The demo producer is published and attested the same way as `ghcr.io/sukhmanaulakh18/streamcore-demo-producer:X.Y.Z`.
3. **release:** creates the GitHub release with the notes, the image digest and the three files; a pre-release tag is marked as one.

Each SBOM lists the Java dependencies of its image, not the packages of the base image. `SHA256SUMS` detects a damaged download; it is not itself signed.

## Verify a release

```sh
gh release download vX.Y.Z --dir /tmp/streamcore-release
(cd /tmp/streamcore-release && sha256sum -c SHA256SUMS)
java -jar /tmp/streamcore-release/streamcore-cli-X.Y.Z.jar --version
gh attestation verify oci://ghcr.io/sukhmanaulakh18/streamcore-control-plane@sha256:<digest> --owner SukhmanAulakh18
gh attestation verify oci://ghcr.io/sukhmanaulakh18/streamcore-control-plane@sha256:<digest> --owner SukhmanAulakh18 --predicate-type https://cyclonedx.org/bom
```

The digest is in the release notes. Running that image: [production stack](deploy/production.md#released-image).

## If a run fails

Re-run the failed jobs if the cause was temporary. If nothing was published and the code must change, delete the tag (`git push origin :refs/tags/vX.Y.Z`), fix, and tag again. Once an image or release is public, do not reuse the version: release the next one.
