# Research: what an enterprise-ready StreamCore needs, and where AI fits (December 2026)

This note records what was read before ADR-0028 and ADR-0029. Most sources are vendor blogs, preprints or secondary
commentary, not standards; the claims below are what those sources say, not results measured here. Primary documents
(the MCP specification, the OWASP lists, Spring reference docs) should be checked before a claim is repeated.

## What StreamCore already has

Server-side sessions and Argon2id passwords, four roles per workspace, hashed API keys and personal access tokens, a
hash-chained audit log anchored to write-once storage, row-level security, encrypted cluster credentials, workspace
guardrails (second approver, payload visibility), a lab, replay and DLQ tools, rule-based diagnostics with an optional
model, an evaluation set with injection cases, GenAI metrics and traces, a production Compose stack, Terraform, signed
releases and CI with CodeQL and ZAP.

Not there: single sign-on, a second factor, user provisioning from an identity provider, outbound notifications, a way
for AI assistants to use StreamCore, and grounding of the model's advice in the runbooks.

## Findings

### AI assistants for Kafka operations
- Aiven ships an MCP server for Kafka and PostgreSQL that lets assistants inspect topics and messages and trace a bad
  message to its root cause ([Aiven](https://aiven.io/mcp)).
- Conduktor puts AI into incident investigation and says it gathers root-cause context but does not fix problems on its
  own ([Conduktor](https://www.conduktor.io/blog/ai-kafka-operations)).
- AutoMQ recommends narrow, read-only tools (describe topics, read lag, list rebalances) and keeping diagnosis apart from
  write authority ([AutoMQ](https://www.automq.com/blog/mcp-kafka-operations-ai-assistants-boundaries)).
- Many community Kafka MCP servers exist, of uneven quality ([Glama](https://glama.ai/mcp/servers?query=mcp-kafka)).

### How good AI root-cause analysis is
- 2026 benchmarks report that the best agents find the full root cause in roughly half of incidents or less, and that
  agents lock onto louder symptoms ([ORCA-bench](https://arxiv.org/pdf/2607.28545),
  [SRE agent benchmark summary](https://ai.blocksize.hr/blog/en/ai-sre-agents-aiops-incident-response-2026),
  [PagerDuty](https://www.pagerduty.com/resources/ai/learn/sre-agent-benchmark-report/)). StreamCore's own lab cases
  showed the same pattern in its rules: a slow consumer is also reported as stuck.
- Rubrics score fault location, root cause, mitigation, grounding in evidence and misdirection. StreamCore's evaluation
  already scores cause and evidence precision; it does not yet score the suggested fix.

### Risks of giving a model tools
- OWASP's LLM list keeps prompt injection first and, in its 2026 edition, moves excessive agency up to third, applying it
  to any workflow with privileged capabilities ([CSA on the 2026 list](https://cloudsecurityalliance.org/blog/2026/10/21/the-owasp-top-10-for-llm-applications-2026-what-changed-and-why-it-matters),
  [HackerOne](https://www.hackerone.com/blog/owasp-top-10-llms-2025-how-genai-risks-are-evolving)).
- The recurring mitigations are least privilege, approval per action, policy checks on tool calls, budgets and an action
  log ([data governance paper](https://arxiv.org/pdf/2610.33605)).

### MCP
- The 2026-07-28 revision is stateless (no initialize handshake, no session) and aligns authorization with OAuth 2.1 and
  OpenID Connect; the server is a resource server that validates tokens
  ([MCP authorization, 2025-11-25](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization),
  [WorkOS on the 2026 spec](https://workos.com/blog/mcp-2026-spec-agent-authentication)).
- Known attack classes are confused deputy, token passthrough and session hijacking
  ([CSA MCP guide](https://labs.cloudsecurityalliance.org/agentic/agentic-mcp-security-best-practices/)).
- The MCP Java SDK is at 2.2.1 on Maven Central; Spring AI's HTTP MCP transports are unauthenticated by default and need a
  security layer in front ([Spring AI stateless servers](https://docs.spring.io/spring-ai/reference/mcp/server/stateless.html)).

### Enterprise identity
- Buyers check for SAML and OIDC single sign-on, SCIM provisioning whose deprovisioning also revokes sessions and tokens,
  enforceable phishing-resistant MFA, exportable audit logs and RBAC
  ([WorkOS checklist](https://workos.com/blog/enterprise-readiness-checklist-2026),
  [SSOJet](https://ssojet.com/blog/enterprise-identity-checklist-saas)).
- Spring Security 7 has passkeys (WebAuthn) with storage left to the application, and the Boot OAuth2 client for OIDC
  ([passkeys](https://docs.spring.io/spring-security/reference/servlet/authentication/passkeys.html)).

## What follows from this

1. An MCP server is the AI feature with the clearest demand, and it reuses what exists: personal access tokens, roles,
   the audit log and the diagnostics tools. It starts read-only (ADR-0028).
2. Model-proposed actions are worth having only behind the existing second-approver guardrail, never as autonomous
   writes.
3. Grounding the model's fix in the runbooks needs no vector database: the runbooks are a few dozen sections.
4. Single sign-on and a second factor are the first enterprise gaps; SCIM and outbound notifications follow
   (ADR-0029). Kubernetes stays out, as ADR-0024 decided, until someone needs it.
