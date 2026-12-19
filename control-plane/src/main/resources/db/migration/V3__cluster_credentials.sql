-- Phase 4.2: encrypted cluster credentials (ADR-0017). The ciphertext is the versioned envelope; the key encryption
-- keys are never stored here. credential_summary holds only non-secret facts (mechanism, user name, which PEMs exist).
alter table clusters
    add column credentials_ciphertext bytea,
    add column credentials_key_id     text,
    add column credential_summary     jsonb;

alter table clusters add constraint clusters_credentials_complete check (
    (credentials_ciphertext is null) = (credentials_key_id is null)
    and (credentials_ciphertext is null) = (credential_summary is null));

alter table clusters drop constraint clusters_security_protocol_check;
alter table clusters add constraint clusters_security_protocol_check
    check (security_protocol in ('PLAINTEXT', 'SSL', 'SASL_PLAINTEXT', 'SASL_SSL'));

-- The runtime role already has select, insert, update and delete on clusters (V2); the new columns need no new grant.
