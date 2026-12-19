# ADR-0017: Cluster credentials use envelope encryption with AES-256-GCM

## Status
Accepted (2026-12-19). Implemented in Phase 4.

## Context
Phase 4 adds SASL and TLS clusters, so StreamCore must store Kafka passwords and private keys. A leaked database dump, backup or log line must not reveal them (threat T-3).

## Options considered
1. Store credentials in plain text and rely on database access control
2. Encrypt with one application key directly
3. Envelope encryption: a random data key per credential, wrapped by a key-encryption key held outside the database
4. An external secret manager (Vault, a cloud KMS) only

## Decision
Option 3, with an interface that lets option 4 plug in later.
- Each credential set is serialised to JSON and encrypted with a fresh 256-bit data key using AES-256-GCM with a random 96-bit nonce.
- The data key is wrapped with AES-256-GCM by a key-encryption key (KEK). KEKs come from `STREAMCORE_KEYRING`, a list of `id:base64key` entries (or a file named by `STREAMCORE_KEYRING_FILE`), never from the database. The first entry is the primary and is used for new writes; the others remain readable, so keys can be rotated.
- The stored value is a versioned binary record: format version, KEK id, wrapped data key, nonce and ciphertext with its tag.
- The associated data binds the ciphertext to its row: `workspace_id`, `cluster_id` and the format version. A ciphertext copied to another row fails to decrypt.
- Credentials are write-only through the API. Responses carry only a `credentialSummary`: the SASL mechanism and username, and whether a CA or client certificate is stored.
- Decrypted credentials live only in memory for the life of a Kafka client and are never logged. `toString()` on credential types prints `***`, and a log filter masks values for known secret keys (`sasl.jaas.config`, `ssl.key.password` and similar).
- The control plane refuses to start when a cluster row references a KEK id missing from the keyring, and when the keyring is empty while credentials exist. A development key is generated only with an explicit `streamcore.crypto.dev-key=true`, never by default.
- Supported security protocols: `PLAINTEXT`, `SSL`, `SASL_PLAINTEXT` and `SASL_SSL`, with SASL mechanisms `PLAIN`, `SCRAM-SHA-256` and `SCRAM-SHA-512`, and PEM truststores and keystores.

## Reasons
- A database dump alone reveals nothing, because the KEK is not in it.
- Per-record data keys limit what one leaked key exposes and keep KEK rotation cheap: only the data keys are re-wrapped, not the data.
- AES-GCM is authenticated, so tampering is detected; binding the associated data to the row prevents swapping ciphertexts.
- The JDK provides AES-GCM; no new cryptography dependency is needed.

## Trade-offs
- The operator must keep the keyring safe and backed up; losing it means re-entering every credential.
- Random nonces with one data key per record keep the GCM nonce-reuse risk negligible, but only because each data key encrypts a single message.

## Validation
Unit tests: round trip, tamper detection on every field, AAD mismatch when the row changes, unknown KEK id, rotation (old key readable, new writes use the primary), and that nothing secret appears in `toString()` or the logs (captured log appender test). Integration test: credentials are never present in any API response or in the database in plain text.

## Revisit when
Users ask to keep credentials in Vault or a cloud KMS; that becomes another implementation of the same key-wrapping interface.
