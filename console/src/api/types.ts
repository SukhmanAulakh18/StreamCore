// Hand-written mirror of docs/api/openapi.yaml (version 0.5.1). Keep in sync with the contract.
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
  isSandbox?: boolean;
}

export interface ClusterUpdate {
  name?: string;
  bootstrapServers?: string;
  securityProtocol?: SecurityProtocol;
  credentials?: ClusterCredentials;
  clearCredentials?: boolean;
  isSandbox?: boolean;
}

export interface Cluster {
  id: string;
  name: string;
  bootstrapServers: string;
  securityProtocol: SecurityProtocol;
  credentialSummary: CredentialSummary | null;
  isSandbox: boolean;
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

export type DlqSource = "marked" | "convention" | "no";

export interface TopicSummary {
  name: string;
  partitionCount: number;
  replicationFactor: number;
  internal: boolean;
  messageCount: number;
  dlq: DlqSource;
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
  dlq: DlqSource;
  partitions: PartitionInfo[];
  configs: Record<string, string>;
}

export type PayloadEncoding = "utf8" | "json" | "base64";

export interface Payload {
  encoding: PayloadEncoding;
  /** Null when the content is hidden for the caller's role (ADR-0026). */
  text: string | null;
  sizeBytes: number;
  truncated: boolean;
  redacted: boolean;
}

export interface EventHeader {
  key: string;
  value: Payload | null;
}

export interface DlqInfo {
  exceptionMessage: string | null;
  exceptionClass: string | null;
  originalTopic: string | null;
  originalPartition: number | null;
  originalOffset: number | null;
}

export interface KafkaEvent {
  partition: number;
  offset: number;
  timestamp: string;
  key: Payload | null;
  value: Payload | null;
  headers: EventHeader[];
  /** True when the caller's role is below the workspace's payload role. */
  redacted: boolean;
  dlq: DlqInfo | null;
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

export interface WorkspaceSettings {
  requireSecondApprover: boolean;
  payloadMinRole: Role;
  requireSso: boolean;
  requireMfa: boolean;
  modelProposals: boolean;
  warning: string | null;
}

export interface SsoProvider {
  id: string;
  displayName: string;
}

export interface SsoIdentity {
  id: string;
  providerId: string;
  providerName: string;
  email: string | null;
  createdAt: string;
  lastLoginAt: string | null;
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
  setupToken?: string;
}

export interface SetupStatus {
  setupTokenRequired: boolean;
  registrationOpen: boolean;
  passkeys: { available: boolean };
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
  signedIn: boolean;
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

export interface AccessToken {
  id: string;
  name: string;
  prefix: string;
  role: Role;
  user: User;
  createdAt: string;
  expiresAt: string;
  lastUsedAt: string | null;
  revokedAt: string | null;
}
export type AccessTokenPage = Page<AccessToken>;

export interface AccessTokenCreate {
  name: string;
  role: ApiKeyRole;
  expiresInDays: number;
}

/** `token` is returned once; never persist it. */
export interface AccessTokenCreated extends AccessToken {
  token: string;
}

export type AuditActorType = "user" | "api_key" | "access_token" | "system";

export interface AuditEvent {
  /** The target's current name, or "deleted" / "no longer a member"; null when the target reads as it is. */
  targetLabel: string | null;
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

// ---- Sandbox, DLQs, replay and the reliability lab (contract v0.5.0) ----

export interface TopicSettings {
  /** true or false marks the topic; null returns to the name convention. */
  dlq: boolean | null;
}

export type ReplayStatus =
  | "planned"
  | "approved"
  | "running"
  | "succeeded"
  | "failed"
  | "cancelled"
  | "rejected"
  | "expired";

export interface ReplaySource {
  clusterId: string;
  /** Set only once the cluster has been deleted. */
  clusterName?: string;
  topic: string;
  partition: number;
  fromOffset: number;
  /** Inclusive. */
  toOffset: number;
  filter?: string;
}

export interface ReplayTarget {
  clusterId: string;
  /** Set only once the cluster has been deleted. */
  clusterName?: string;
  topic: string;
  partition?: number | null;
}

export interface ReplayOptions {
  keepKeys?: boolean;
  keepHeaders?: boolean;
  keepTimestamps?: boolean;
  recordsPerSecond?: number;
  maxRecords?: number;
}

export interface ReplayCreate {
  source: ReplaySource;
  target: ReplayTarget;
  options?: ReplayOptions;
}

export interface ReplayPlan {
  records: number;
  bytes: number;
  firstOffset: number | null;
  lastOffset: number | null;
  production: boolean;
  samples: KafkaEvent[];
}

export interface ReplayJob {
  id: string;
  status: ReplayStatus;
  source: ReplaySource;
  target: ReplayTarget;
  options: ReplayOptions;
  plan: ReplayPlan;
  recordsDone: number;
  lastSourceOffset: number | null;
  requestedBy: User;
  approvedBy: User | null;
  createdAt: string;
  updatedAt: string;
  /** A planned job expires 24 h after creation. */
  expiresAt: string;
  error: string | null;
  /** A person planned it from a model's proposal, which is unverified. */
  proposedByModel: boolean;
  /** The diagnostic report that held the proposal. */
  proposalReportId: string | null;
}
export type ReplayJobPage = Page<ReplayJob>;

export type Invariant =
  | "no_loss"
  | "no_duplicates"
  | "per_key_order"
  | "invalid_to_dlq"
  | "bounded_latency"
  | "lag_recovers"
  | "bounded_memory"
  | "progress_after_outage";

export type ExperimentId =
  | "duplicate"
  | "delay"
  | "reorder"
  | "invalid_schema"
  | "slow_consumer"
  | "consumer_crash"
  | "dependency_failure"
  | "burst"
  | "saturation";

export type SampleBugId =
  | "commit_before_process"
  | "not_idempotent"
  | "parallel_breaks_order"
  | "crash_on_invalid"
  | "no_dependency_timeout"
  | "unbounded_buffer"
  | "slow_poll_loop";

export interface Experiment {
  id: ExperimentId;
  name: string;
  description: string;
  invariants: Invariant[];
  /** Ids of the sample bugs this experiment is designed to catch. */
  catches: string[];
  defaults: Record<string, unknown>;
  limits: Record<string, unknown>;
}

export interface SampleBug {
  id: SampleBugId;
  description: string;
}

export interface ExperimentCatalogue {
  items: Experiment[];
  sampleBugs: SampleBug[];
  /** Experiment id to the reason it cannot be started right now. */
  unavailable: Partial<Record<ExperimentId, string>>;
}

export interface LabRunCreate {
  experiment: ExperimentId;
  clusterId: string;
  config?: Record<string, unknown>;
  sampleBugs?: SampleBugId[];
}

export type LabRunStatus = "running" | "passed" | "failed" | "error" | "cancelled";

export interface InvariantResult {
  invariant: Invariant;
  passed: boolean;
  evidence: Record<string, unknown>;
}

export interface LabReport {
  environment: Record<string, unknown>;
  config: Record<string, unknown>;
  baseline: Record<string, unknown>;
  fault: Record<string, unknown>;
  invariants: InvariantResult[];
  limitHit: string | null;
  cleanup: "done" | "partial" | "failed";
}

export interface LabRun {
  id: string;
  experiment: ExperimentId;
  clusterId: string;
  sampleBugs: SampleBugId[];
  status: LabRunStatus;
  startedBy: User;
  startedAt: string;
  finishedAt: string | null;
  report: LabReport | null;
}
export type LabRunPage = Page<LabRun>;

// ---- diagnostics (ADR-0023) ----

export type DiagnosticStatus = "RUNNING" | "DONE" | "FAILED";
export type DiagnosticSeverity = "CRITICAL" | "WARNING" | "INFO";

export interface DiagnosticCounts {
  critical: number;
  warning: number;
  info: number;
}

export interface DiagnosticReportSummary {
  id: string;
  clusterId: string;
  status: DiagnosticStatus;
  startedAt: string;
  finishedAt: string | null;
  /** Email or API key prefix. */
  startedBy: string;
  counts: DiagnosticCounts;
  error: string | null;
}
export type DiagnosticReportList = Page<DiagnosticReportSummary>;

export interface DiagnosticEvidence {
  kind: "topic" | "partition" | "group" | "group-partition";
  topic: string | null;
  partition: number | null;
  group: string | null;
  metric: string;
  value: string;
  threshold: string | null;
}

export interface DiagnosticFinding {
  ruleId: string;
  severity: DiagnosticSeverity;
  title: string;
  explanation: string;
  evidence: DiagnosticEvidence[];
  nextChecks: string[];
  /** Anchor of the rule's section in docs/runbooks/kafka-incidents.md; null in older reports. */
  runbook: string | null;
  /** The finding that likely caused this one (ADR-0030); null when none does, absent in older reports. */
  explainedBy?: { ruleId: string; title: string } | null;
}

export type DiagnosticModelStatus = "OK" | "REFUSED" | "FAILED" | "SKIPPED" | "SKIPPED_BUDGET";

export interface DiagnosticEvidenceRef {
  kind: DiagnosticEvidence["kind"];
  topic: string | null;
  partition: number | null;
  group: string | null;
}

export interface DiagnosticHypothesis {
  cause: string;
  /** A rule id, `none` or `other`; absent or null in reports that have none. */
  category?: string | null;
  confidence: "low" | "medium" | "high";
  evidence: DiagnosticEvidenceRef[];
  explanation: string;
  droppedEvidence: number;
  unsupported: boolean;
}

/** A replay the model proposed, checked against the snapshot. Unverified; nothing runs until a person plans it. */
export type DiagnosticProposal = {
  reason: string;
  status: "open" | "planned" | "dismissed";
  replayId: string | null;
  /** The offset reset requested from an offset-reset proposal. */
  offsetResetId?: string;
} & (
  | { kind: "replay"; sourceTopic: string; targetTopic: string; sourcePartition: number; fromOffset: number; toOffset: number }
  | { kind: "offset-reset"; group: string; topic: string; offsetTarget: "earliest" | "latest" | "timestamp" | "shift"; timestamp?: string; shift?: number }
);

export type OffsetResetStatus = "pending" | "approved" | "applied" | "failed" | "rejected" | "cancelled" | "expired";

export interface OffsetResetTarget {
  kind: "earliest" | "latest" | "timestamp" | "offset" | "shift";
  timestamp?: string;
  offsets?: Record<string, number>;
  shift?: number;
}

export interface OffsetResetCreate {
  clusterId: string;
  group: string;
  topic: string;
  partitions?: number[];
  target: OffsetResetTarget;
  reason: string;
}

export interface OffsetResetPartition {
  partition: number;
  /** Null when the group has no commit on the partition. */
  currentOffset: number | null;
  newOffset: number;
  skipped: number;
  reread: number;
}

export interface OffsetReset {
  id: string;
  status: OffsetResetStatus;
  clusterId: string;
  /** Set only once the cluster has been deleted. */
  clusterName?: string;
  group: string;
  topic: string;
  target: OffsetResetTarget;
  reason: string;
  plan: { production: boolean; partitions: OffsetResetPartition[]; skipped: number; reread: number };
  requestedBy: User;
  approvedBy: User | null;
  createdAt: string;
  updatedAt: string;
  expiresAt: string;
  error: string | null;
  proposedByModel: boolean;
  proposalReportId: string | null;
}

export interface OffsetResetPage {
  items: OffsetReset[];
  nextCursor: string | null;
}

/** The optional model's part of a report. All its text is model-generated and unverified. */
export interface DiagnosticModelSection {
  used: boolean;
  /** Why no model result is shown; null when used. */
  reason: string | null;
  status: DiagnosticModelStatus;
  provider: string | null;
  model: string | null;
  /** Set only when another model than the requested one served the response. */
  requestedModel: string | null;
  effort: string | null;
  turns: number | null;
  toolCalls: number | null;
  /** Uncached input; cached input is counted in the two cache fields. */
  inputTokens: number | null;
  outputTokens: number | null;
  cacheCreationInputTokens: number | null;
  cacheReadInputTokens: number | null;
  stopReason: string | null;
  latencyMs: number | null;
  /** An estimate from configured prices; null when the serving model has none. */
  estimatedCostUsd: number | null;
  hypotheses: DiagnosticHypothesis[];
  summary: string | null;
  droppedEvidence: number | null;
  error: string | null;
  /** The runbook section the model cited, or null. */
  runbook: string | null;
  proposal?: DiagnosticProposal | null;
  /** Why the model's proposal was not kept. */
  proposalDropped?: string | null;
}

/** Only the parts of the snapshot that the console shows. */
export interface DiagnosticSnapshot {
  firstAt: string;
  secondAt: string;
  windowMillis: number;
  topics: unknown[];
  groups: unknown[];
  limits: { maxTopics: number; maxGroups: number; topicsCapped: boolean; groupsCapped: boolean };
}

export interface DiagnosticReport {
  id: string;
  workspaceId: string;
  clusterId: string;
  status: DiagnosticStatus;
  startedAt: string;
  finishedAt: string | null;
  startedBy: string;
  /** Set only when DONE. */
  snapshot: DiagnosticSnapshot | null;
  findings: DiagnosticFinding[];
  model: DiagnosticModelSection;
  error: string | null;
}

export type WebhookFormat = "json" | "slack" | "pagerduty";
export type WebhookEvent = "diagnostics.finding" | "lab.run_finished" | "replay.approval_needed" | "offset_reset.approval_needed";

export interface Webhook {
  id: string;
  name: string;
  url: string;
  format: WebhookFormat;
  events: WebhookEvent[];
  enabled: boolean;
  createdAt: string;
  lastDeliveryStatus: "pending" | "delivered" | "failed" | null;
}
export type WebhookPage = Page<Webhook> & {
  /** False while the operator's webhook host allowlist is empty. */
  hostsAllowed: boolean;
};

export interface WebhookCreate {
  name: string;
  format: WebhookFormat;
  events: WebhookEvent[];
  url?: string;
  routingKey?: string;
}
export interface WebhookCreated {
  webhook: Webhook;
  secret: string | null;
}
export interface WebhookDelivery {
  id: string;
  event: string;
  status: "pending" | "delivered" | "failed";
  attempts: number;
  nextAttemptAt: string | null;
  lastStatusCode: number | null;
  lastError: string | null;
  createdAt: string;
  deliveredAt: string | null;
}
export type WebhookDeliveryPage = Page<WebhookDelivery>;

/** A right password for an account with a second factor: nobody is signed in yet. */
export interface SecondFactorNeeded {
  secondFactorRequired: true;
  /** Passkeys are configured and this account has one. */
  passkey: boolean;
}
export interface Passkey {
  id: string;
  name: string;
  createdAt: string;
  lastUsedAt: string | null;
}
export interface PasskeyCreationOptions {
  challenge: string;
  rp: { id: string; name: string };
  user: { id: string; name: string; displayName: string };
  pubKeyCredParams: { type: "public-key"; alg: number }[];
  excludeCredentials: { type: "public-key"; id: string }[];
  authenticatorSelection: { residentKey: "preferred"; userVerification: "required" };
  attestation: "none";
  timeout: number;
}
export interface PasskeyRequestOptions {
  challenge: string;
  rpId: string;
  allowCredentials: { type: "public-key"; id: string }[];
  userVerification: "required";
  timeout: number;
}
/** What navigator.credentials returned, binary fields as base64url. */
export interface PasskeyCredential {
  id: string;
  rawId: string;
  type: "public-key";
  response: {
    clientDataJSON: string;
    attestationObject?: string;
    authenticatorData?: string;
    signature?: string;
    userHandle?: string;
  };
}
export interface TotpStatus {
  enabled: boolean;
  recoveryCodesRemaining: number;
}
export interface TotpSecret {
  secret: string;
  otpauthUri: string;
}
export interface RecoveryCodes {
  recoveryCodes: string[];
}
export interface ScimToken {
  id: string;
  prefix: string;
  createdBy: { id: string; email: string; displayName: string };
  createdAt: string;
  lastUsedAt: string | null;
  revokedAt: string | null;
}
export interface ScimTokenCreated extends ScimToken {
  token: string;
}
export interface ScimGroupRole {
  groupId: string;
  displayName: string;
  role: "viewer" | "operator" | "admin" | null;
  members: number;
}
