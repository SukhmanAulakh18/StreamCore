# ADR-0003: Gradle (Kotlin DSL) as the only Java build

## Status
Accepted (2026-12-19).

## Context
The proposal says to choose Gradle or Maven and use it consistently.

## Options considered
Maven; Gradle with the Groovy DSL; Gradle with the Kotlin DSL.

## Decision
Gradle 8.14 with the Kotlin DSL, a version catalog (`gradle/libs.versions.toml`) and the committed wrapper.

## Reasons
- Multi-module builds with shared conventions.
- Good JMH (`me.champeau.jmh`) and Testcontainers support.
- Typed build scripts.
- The wrapper pins the exact Gradle version for every contributor and for CI.

## Trade-offs
Gradle is harder to learn than Maven, and the build logic is code that needs review.

## Validation
`./gradlew build` is the only command CI and contributors need.

## Revisit when
Build times or complexity become a measured problem.
