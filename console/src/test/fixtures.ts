import type { Cluster, KafkaEvent, Payload, ReplayJob } from "@/api/types";

export const pl = (text: string, extra: Partial<Payload> = {}): Payload => ({ encoding: "utf8", text, sizeBytes: text.length, truncated: false, redacted: false, ...extra });

export const sandbox: Cluster = {
  id: "c-sandbox", name: "demo", bootstrapServers: "kafka:9092", securityProtocol: "PLAINTEXT", credentialSummary: null, isSandbox: true,
  createdAt: "2026-12-01T10:00:00Z", updatedAt: "2026-12-01T10:00:00Z",
};
export const prod: Cluster = { ...sandbox, id: "c-prod", name: "payments-prod", bootstrapServers: "prod:9092", isSandbox: false };

export const event = (offset: number, extra: Partial<KafkaEvent> = {}): KafkaEvent => ({
  partition: 0, offset, timestamp: "2026-12-01T10:00:00Z", key: pl("k" + offset), value: pl("v" + offset), headers: [], dlq: null, redacted: false, ...extra,
});

export const user = { id: "u-1", email: "ada@example.com", displayName: "Ada Admin" };

export const job = (extra: Partial<ReplayJob> = {}, production = false): ReplayJob => ({
  id: "11111111-aaaa-bbbb-cccc-000000000001",
  status: "planned",
  source: { clusterId: "c-sandbox", topic: "orders.dlq", partition: 0, fromOffset: 10, toOffset: 19 },
  target: { clusterId: production ? "c-prod" : "c-sandbox", topic: "orders" },
  options: { keepKeys: true, keepHeaders: true, keepTimestamps: false, recordsPerSecond: 500, maxRecords: 100000 },
  plan: { records: 10, bytes: 2048, firstOffset: 10, lastOffset: 19, production, samples: [event(10), event(11)] },
  recordsDone: 0, lastSourceOffset: null, requestedBy: user, approvedBy: null,
  createdAt: "2026-12-01T10:00:00Z", updatedAt: "2026-12-01T10:00:00Z", expiresAt: "2026-12-02T10:00:00Z", error: null, proposedByModel: false, proposalReportId: null,
  ...extra,
});
