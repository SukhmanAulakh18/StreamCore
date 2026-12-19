# ADR-0007: Self-hosted first; hosted edition uses synthetic workloads only

## Status
Accepted (2026-12-19).

## Context
A hosted service connecting to customer clusters must store their credentials and connect to addresses that users type in (SSRF risk, threat T-2). That is a heavy security and operational burden for an early project.

## Decision
- v0.1 is self-hosted with Docker Compose.
- The public site serves docs plus a sandbox with synthetic data only.
- Hosted access to private clusters waits for an outbound **connector agent** that runs inside the customer's network and connects out to StreamCore, so StreamCore never connects inward.

## Trade-offs
Self-hosting is slower to adopt than a sign-up-and-go product.

## Revisit when
The connector agent exists and has passed a security review.
