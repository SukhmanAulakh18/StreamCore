# Certificate problems

Leads here: browsers warn about the certificate, `curl` fails the TLS handshake, or Caddy logs ACME errors. Caddy obtains and renews certificates by itself; there is no alert for expiry.

## Checks

```bash
docker compose logs --since 24h caddy | grep -iE 'acme|certificate|challenge|error' | tail -30
grep -E '^STREAMCORE_(DOMAIN|TLS_MODE)' .env
dig +short your.domain                       # must be the Elastic IP
curl -sI http://your.domain/                 # from another machine: port 80 reachable, 301
echo | openssl s_client -connect your.domain:443 -servername your.domain 2>/dev/null | openssl x509 -noout -issuer -dates
```

## Fix

| Cause | Fix |
|---|---|
| DNS missing or wrong | Fix the `A` record; also remove an `AAAA` record the host does not serve |
| Ports 80/443 blocked, or `allowed_ingress_cidrs` narrowed | Open them to the certificate authority (Terraform) |
| `STREAMCORE_TLS_MODE=internal` left over from testing | Remove it, then `docker compose up -d` |
| Wrong `STREAMCORE_DOMAIN` | Correct `.env`, then `docker compose up -d` |
| Certificate authority rate limit | Wait for the time in the log. Do not delete the `caddy-data` volume: it holds the certificates and account |

Then `docker compose restart caddy` to retry at once.

## Verify

The `openssl x509` command shows a public issuer and dates in the future; the browser shows no warning. HSTS is sent for a year: once browsers have seen it, a broken certificate cannot be clicked through, on this name **and its subdomains**.

## Not verified

No certificate has been requested from a public certificate authority; only the test-only internal CA ran.
