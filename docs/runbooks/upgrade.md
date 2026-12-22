# Upgrade

Leads here: a new release or a security fix. There is one host and one application instance, so **an upgrade is downtime** (seconds to minutes).

## Checks

```bash
docker compose ps
git -C /opt/streamcore/app status --short     # local edits would be lost or conflict
```

Read the release notes for new settings and database migrations. Flyway migrations only go forward: going back means restoring the backup taken below with the old version.

## Upgrade

```bash
./backup.sh                                   # keep its name
git -C /opt/streamcore/app log -1 --format=%H  # note the current commit
git -C /opt/streamcore/app fetch --tags && git -C /opt/streamcore/app checkout <tag>
docker compose pull --ignore-buildable         # the pinned third-party images
# then ONE of: set the new STREAMCORE_IMAGE in .env, or: docker compose build app
docker compose up -d --wait
```

## Verify

`docker compose ps` shows every service healthy, `curl -s https://your.domain/health/ready` answers `UP`, and you can sign in.

## Roll back

Check out the old commit and image. If the new version applied a migration (`docker compose logs app | grep -i migrat`), the old one may not run against the database: [restore](backup-and-restore.md#restore) the backup from before the upgrade with `--force`. Changes made after that backup are lost.

## Not verified

No upgrade between two releases has been run; there are no releases yet.
