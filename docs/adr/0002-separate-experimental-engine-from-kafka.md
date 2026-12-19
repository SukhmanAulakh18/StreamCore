# ADR-0002: Keep the experimental engine separate from user workloads

## Status
Accepted (2026-12-19).

## Context
StreamCore has two goals: teaching how a broker works (the engine), and helping people with real Kafka systems (Connect). Mixing them would push unproven code into users' data paths, or slow the product down waiting for the engine.

## Options considered
1. Run user traffic on the engine
2. Use only Kafka and drop the engine
3. Two separate engines with a hard boundary

## Decision
Option 3. The engine is used only by the Lab, benchmarks and documentation. All user workloads go through Apache Kafka via the official clients.

## Reasons
- Users get Kafka's proven guarantees.
- The engine can change freely and fail safely.

## Trade-offs
Two code paths to maintain. Lab experiments on the engine do not directly prove anything about Kafka.

## Validation
No control-plane code path lets a user connect user workloads to the engine. The engine's README and the UI both label it experimental.

## Revisit when
The engine passes independent correctness testing (for example Jepsen-style tests). Even then, any Kafka-compatibility claim needs a protocol compatibility test suite.
