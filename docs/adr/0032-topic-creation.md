# ADR-0032: StreamCore may create topics

Status: Accepted

## Context

Until now nothing in StreamCore changed a cluster except a replay, which writes records to a topic that already exists, and a lab run on a sandbox. A new user who wanted a replay target had to leave StreamCore and use Kafka's own tools. ADR-0014 keeps inspection read-only and a source scan fails the build on any Admin call that changes a cluster.

## Decision

One operation creates a topic: `POST .../clusters/{clusterId}/topics`, used by the console and `streamcore topics create`.

- **Who.** An operator or above on a sandbox cluster, with a session, an access token or an API key. On a cluster that is not a sandbox: an admin or above, in a console session, with `confirmTopic` equal to the new name. Access tokens and API keys are refused there, as for approving a production replay (ADR-0024). No second approver is required: creating a topic moves no data.
- **Limits.** 1 to `streamcore.topics.max-partitions` (100) partitions. A replication factor of 1 to the number of brokers. Names follow Kafka (`A-Za-z0-9._-`, at most 249 characters, not `.` or `..`) and may not start with `__`.
- **Configs.** Only `retention.ms` and `cleanup.policy`. Every other key is refused: the rest change durability, resource use or availability, and need more thought than a form gives.
- **Rate.** At most `streamcore.topics.creations-per-minute` (10) attempts per workspace.
- **Audit.** `topic.created`, with the cluster, partitions, replication factor, configs and whether the cluster is production.
- **Boundary.** The write lives in one class (`AdminTopicCreator`) behind its own interface. `KafkaGateway` and `KafkaSession` stay read-only, so diagnostics and MCP cannot reach it. The source scan allows `createTopics` in that file only.

## Not decided here: deleting topics

StreamCore does not delete topics. It destroys data that cannot be restored, and applications that auto-create may bring the topic back empty with other settings. Kafka's own tools and the cluster's ACLs are the right place.

## Consequences

The credential stored for a cluster needs the `CREATE` permission for this to work; without it Kafka refuses and nothing changes. The audit record is written after Kafka has created the topic, so a database failure at that moment leaves a topic with no record (the request fails, and the failure is logged). The rate limit is per control plane instance.
