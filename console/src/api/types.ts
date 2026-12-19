// Hand-written mirror of docs/api/openapi.yaml (version 0.3.0). Keep in sync with the contract.
// int64 values (offsets, lag, sizes) arrive as JSON numbers and are treated as `number`.

export interface ProblemField {
  field: string;
  message: string;
}

export interface Problem {
  type: string;
  title: string;
  status: number;
  detail?: string;
  instance?: string;
  errors?: ProblemField[];
}

export type SecurityProtocol = "PLAINTEXT";

export interface ClusterCreate {
  name: string;
  bootstrapServers: string;
  securityProtocol?: SecurityProtocol;
}

export interface ClusterUpdate {
  name?: string;
  bootstrapServers?: string;
}

export interface Cluster {
  id: string;
  name: string;
  bootstrapServers: string;
  securityProtocol: SecurityProtocol;
  createdAt: string;
  updatedAt: string;
}

export interface Page<T> {
  items: T[];
  nextCursor: string | null;
}
export type ClusterPage = Page<Cluster>;

export interface ConnectionTest {
  ok: boolean;
  latencyMs: number;
  clusterId?: string | null;
  brokerCount?: number | null;
  controllerId?: number | null;
  error?: string | null;
}

export interface TopicSummary {
  name: string;
  partitionCount: number;
  replicationFactor: number;
  internal: boolean;
  messageCount: number;
}
export type TopicSummaryPage = Page<TopicSummary>;

export interface PartitionInfo {
  partition: number;
  leader: number | null;
  replicas: number[];
  inSyncReplicas: number[];
  startOffset: number;
  endOffset: number;
}

export interface TopicDetail {
  name: string;
  internal: boolean;
  partitions: PartitionInfo[];
  configs: Record<string, string>;
}

export type PayloadEncoding = "utf8" | "json" | "base64";

export interface Payload {
  encoding: PayloadEncoding;
  text: string;
  sizeBytes: number;
  truncated: boolean;
  redacted: boolean;
}

export interface EventHeader {
  key: string;
  value: Payload | null;
}

export interface KafkaEvent {
  partition: number;
  offset: number;
  timestamp: string;
  key: Payload | null;
  value: Payload | null;
  headers: EventHeader[];
}

export interface EventPage {
  items: KafkaEvent[];
  partition: number;
  startOffset: number;
  endOffset: number;
  nextOffset: number | null;
  scanned: number;
  scanLimitReached: boolean;
}

export interface ConsumerGroupSummary {
  groupId: string;
  state: string;
  members: number;
  totalLag: number;
}
export type ConsumerGroupSummaryPage = Page<ConsumerGroupSummary>;

export interface PartitionLag {
  topic: string;
  partition: number;
  committedOffset: number;
  endOffset: number;
  lag: number;
  memberId?: string | null;
}

export interface GroupMember {
  memberId: string;
  clientId: string;
  host: string;
  assignments: { topic: string; partition: number }[];
}

export interface ConsumerGroupDetail {
  groupId: string;
  state: string;
  members: GroupMember[];
  partitions: PartitionLag[];
  totalLag: number;
}

export interface StreamSample {
  at: string;
  groups: { groupId: string; totalLag: number }[];
  topics: { name: string; endOffsetSum: number; recordsPerSecond: number | null }[];
}

export interface Health {
  status: "UP" | "DOWN";
}

export interface EventQuery {
  partition: number;
  fromOffset?: number;
  fromEnd?: number;
  limit?: number;
  filter?: string;
}
