# ADR-0010: Partition keyed records by CRC32C

## Status
Accepted (2026-12-19). Implemented in Phase 2.

## Context
Topics have several partitions, each an independent log. Producers that give a key expect records with the same key to land in the same partition, so ordering per key holds. The engine needs a deterministic key-to-partition function.

## Options considered
1. Kafka-compatible murmur2
2. Java `hashCode` of the key bytes
3. CRC32C of the key bytes

## Decision
Keyed records go to partition `CRC32C(key) mod N`. Records with a null key are spread round robin, one counter per topic.

## Reasons
- CRC32C is fully specified, so the mapping is stable across JVMs and versions. `Arrays.hashCode` is specified too, but it is a weak hash with poor spread on short keys.
- It is hardware-accelerated in the JDK.
- It is already used for record checksums, so there is no new algorithm to maintain.
- The engine makes no Kafka-compatibility claim (ADR-0002), so there is no murmur2 mapping to uphold.

## Trade-offs
- The same key may map to a different partition than in Kafka.
- Changing the partition count remaps keys (as in Kafka). In v1 the partition count is therefore fixed at topic creation.

## Validation
`PartitionerTest`, `BrokerTest`.

## Revisit when
A Kafka-compatibility layer is attempted.
