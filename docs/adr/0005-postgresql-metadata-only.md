# ADR-0005: PostgreSQL for metadata only

## Status
Accepted (2026-12-19).

## Context
The control plane needs transactional storage for users, workspaces, jobs and audit records. Copying Kafka's data plane into it would duplicate data, cost storage, and turn PostgreSQL into a sensitive-data store.

## Decision
PostgreSQL holds metadata, job state, results and audit records. Event payloads, offsets and lag history are not copied; they are read live from Kafka or exported to Prometheus.

## Trade-offs
Some views (for example historic lag) depend on Prometheus retention.

## Revisit when
A demonstrated requirement (such as searching across historic events) justifies a separate, purpose-built store.
