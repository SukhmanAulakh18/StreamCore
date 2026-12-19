# Learning curriculum

Each phase has reading to do **before** coding, and a lesson in this folder written in the 10-part format (plain explanation · the computer science · an analogy · why StreamCore needs it · alternatives · trade-offs · the implementation · tests and failure cases · profiling and debugging · interview questions).

| Phase | Read first (primary sources) | Lesson |
|---|---|---|
| 1. Durable log | Jay Kreps, *The Log: What every software engineer should know about real-time data's unifying abstraction*; Kafka docs §4 "Design" (persistence, efficiency); *OSTEP* ch. 36–42 (I/O, files, crash consistency, journaling); `FileChannel` and `ByteBuffer` Javadoc; *DDIA* ch. 3 (storage) | [01-durable-log.md](01-durable-log.md) |
| 2. Concurrency and networking | *Java Concurrency in Practice* ch. 1–5, 8; JEP 444 (virtual threads); jcstress samples; Google SRE book, "Handling Overload"; Kafka protocol guide (for comparison only) | 02 (Phase 2) |
| 3–4. Full stack and security | Spring Boot and Spring Security reference; Next.js App Router docs; PostgreSQL docs on indexes and transactions; OpenAPI 3.1; OWASP ASVS and the OWASP Top 10 | 03, 04 |
| 5. Reliability | *DDIA* ch. 8–9 and 11; Hookdeck docs on retries and replay; Toxiproxy README; Netflix's chaos engineering principles | 05 |
| 6. Performance | Brendan Gregg, *Systems Performance* ch. 2 (methodologies); JMH samples; Gil Tene, "How NOT to measure latency" (coordinated omission); Google, "The Tail at Scale" | 06 |
| 7. Replication | Raft paper (Ongaro & Ousterhout, 2014); MIT 6.5840 labs 2–3; Kafka KIP-101 (leader epoch); Jepsen analyses of Kafka and Redpanda | 07 |
| 8. AI diagnostics | OWASP Top 10 for LLM Applications; OpenTelemetry GenAI semantic conventions; your LLM provider's tool-use docs | 08 |
| 9. Operations | Google SRE book ch. 4–6 (SLOs, monitoring); AWS Builders' Library ("Timeouts, retries and backoff with jitter"); Terraform tutorials | 09 |

Study products for their trade-offs, not to copy them: Redpanda Console, Redpanda, NATS JetStream, Apache Pulsar, Temporal, Hookdeck, RocksDB. Respect licences, and attribute any idea taken from a specific source in the relevant ADR.
