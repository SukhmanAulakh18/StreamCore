// Hand-written mirror of docs/api/openapi.yaml (version 0.4.0). Keep in sync with the contract.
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

export type SecurityProtocol = "PLAINTEXT" | "SSL" | "SASL_PLAINTEXT" | "SASL_SSL";
export type SaslMechanism = "PLAIN" | "SCRAM-SHA-256" | "SCRAM-SHA-512";

/** Write-only: sent to the server, never returned by any operation. */
export interface ClusterCredentials {
  sasl?: { mechanism: SaslMechanism; username: string; password: string };
  tls?: { caPem?: string; clientCertPem?: string; clientKeyPem?: string; clientKeyPassword?: string };
}

export interface CredentialSummary {
  saslMechanism: string | null;
  saslUsername: string | null;
  tlsCa: boolean;
  tlsClientCert: boolean;
}

export interface ClusterCreate {
  name: string;
  bootstrapServers: string;
  securityProtocol?: SecurityProtocol;
  credentials?: ClusterCredentials;
}

export interface ClusterUpdate {
  name?: string;
  bootstrapServers?: string;
  securityProtocol?: SecurityProtocol;
  credentials?: ClusterCredentials;
  clearCredentials?: boolean;
}

export interface Cluster {
  id: string;
  name: string;
  bootstrapServers: string;
  securityProtocol: SecurityProtocol;
  credentialSummary: CredentialSummary | null;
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

// ---- Accounts, workspaces, invites, API keys, audit (contract v0.4.0) ----

export type Role = "viewer" | "operator" | "admin" | "owner";

export interface User {
  id: string;
  email: string;
  displayName: string;
}

export interface Workspace {
  id: string;
  slug: string;
  name: string;
  createdAt: string;
}

export interface Membership {
  workspace: Workspace;
  role: Role;
}
export type MembershipPage = Page<Membership>;

export interface Me {
  user: User;
  workspaces: Membership[];
}

export interface RegisterRequest {
  email: string;
  password: string;
  displayName: string;
  inviteToken?: string;
}

export interface LoginRequest {
  email: string;
  password: string;
}

export interface PasswordChange {
  currentPassword: string;
  newPassword: string;
}

export interface WorkspaceCreate {
  slug: string;
  name: string;
}

export interface Member {
  user: User;
  role: Role;
  joinedAt: string;
}
export type MemberPage = Page<Member>;

export interface Invite {
  id: string;
  role: Role;
  note: string | null;
  createdBy: User;
  createdAt: string;
  expiresAt: string;
}

export interface InviteCreate {
  role: Role;
  note?: string;
}

/** `token` and `url` are returned once; never persist them. */
export interface InviteCreated extends Invite {
  token: string;
  url: string;
}

export interface InvitePreview {
  workspaceName: string;
  role: Role;
  expiresAt: string;
}

export type ApiKeyRole = "viewer" | "operator" | "admin";

export interface ApiKey {
  id: string;
  name: string;
  prefix: string;
  role: Role;
  createdBy: User;
  createdAt: string;
  expiresAt: string | null;
  lastUsedAt: string | null;
  revokedAt: string | null;
}
export type ApiKeyPage = Page<ApiKey>;

export interface ApiKeyCreate {
  name: string;
  role: ApiKeyRole;
  expiresInDays?: number | null;
}

/** `key` is returned once; never persist it. */
export interface ApiKeyCreated extends ApiKey {
  key: string;
}

export type AuditActorType = "user" | "api_key" | "system";

export interface AuditEvent {
  id: number;
  at: string;
  actorType: AuditActorType;
  actorId: string | null;
  actorLabel: string;
  action: string;
  target: string | null;
  details: Record<string, unknown>;
}
export type AuditEventPage = Page<AuditEvent>;

export interface AuditVerification {
  ok: boolean;
  checked: number;
  firstBrokenId: number | null;
}
