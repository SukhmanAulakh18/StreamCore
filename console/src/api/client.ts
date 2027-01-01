import { notifyUnauthorized, readCookie } from "./session";
import type {
  ApiKeyCreate,
  ApiKeyCreated,
  AccessTokenCreate,
  AccessTokenCreated,
  AccessTokenPage,
  ApiKeyPage,
  AuditEventPage,
  AuditVerification,
  Cluster,
  ClusterCreate,
  ClusterPage,
  ClusterUpdate,
  ConnectionTest,
  DiagnosticReport,
  DiagnosticReportList,
  DiagnosticReportSummary,
  ConsumerGroupDetail,
  ConsumerGroupSummaryPage,
  EventPage,
  EventQuery,
  ExperimentCatalogue,
  Invite,
  InviteCreate,
  InviteCreated,
  InvitePreview,
  LabRun,
  LabRunCreate,
  LabRunPage,
  LoginRequest,
  Me,
  SecondFactorNeeded,
  TotpStatus,
  Passkey,
  PasskeyCreationOptions,
  PasskeyCredential,
  PasskeyRequestOptions,
  TotpSecret,
  RecoveryCodes,
  SsoIdentity,
  SsoProvider,
  Member,
  MemberPage,
  Membership,
  MembershipPage,
  PasswordChange,
  Problem,
  ProblemField,
  RegisterRequest,
  SetupStatus,
  ReplayCreate,
  OffsetReset,
  OffsetResetCreate,
  OffsetResetPage,
  OffsetResetStatus,
  ReplayJob,
  ReplayJobPage,
  ReplayStatus,
  Role,
  TopicDetail,
  TopicSettings,
  TopicSummary,
  TopicSummaryPage,
  Workspace,
  WorkspaceCreate,
  WorkspaceSettings,
  Webhook,
  WebhookCreate,
  WebhookCreated,
  WebhookDeliveryPage,
  WebhookPage,
  ScimGroupRole,
  ScimToken,
  ScimTokenCreated,
  ApiKeyRole,
} from "./types";

export const API = "/api/v1";
const seg = encodeURIComponent;
const wsBase = (ws: string) => `${API}/workspaces/${seg(ws)}`;

/** An RFC 9457 problem (or a transport failure) as a typed error. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string | undefined;
  readonly type: string | undefined;
  readonly fieldErrors: ProblemField[];
  /** Seconds from a Retry-After header (429), when present. */
  readonly retryAfter: number | undefined;

  constructor(init: { status: number; title: string; detail?: string; type?: string; errors?: ProblemField[]; retryAfter?: number }) {
    super(init.detail ? `${init.title}: ${init.detail}` : init.title);
    this.name = "ApiError";
    this.status = init.status;
    this.title = init.title;
    this.detail = init.detail;
    this.type = init.type;
    this.fieldErrors = init.errors ?? [];
    this.retryAfter = init.retryAfter;
  }

  /** First message for a request field, if the server reported one. */
  fieldMessage(field: string): string | undefined {
    return this.fieldErrors.find((e) => e.field === field)?.message;
  }
}

/**
 * Up to two retries, but none for a 4xx or for an unreachable cluster: that request has already waited out the control
 * plane's Kafka timeout (8 s), and retrying would leave the page loading for three times as long.
 */
export function retryQuery(count: number, err: unknown): boolean {
  if (err instanceof ApiError && ((err.status >= 400 && err.status < 500) || err.type?.endsWith("/kafka-unavailable"))) return false;
  return count < 2;
}

export function isAbort(e: unknown): boolean {
  return e instanceof DOMException && e.name === "AbortError";
}

function problemFrom(status: number, statusText: string, body: unknown, retryAfter?: number): ApiError {
  if (body && typeof body === "object") {
    const p = body as Partial<Problem>;
    const errors = Array.isArray(p.errors)
      ? p.errors.filter((e): e is ProblemField => !!e && typeof e.field === "string" && typeof e.message === "string")
      : [];
    return new ApiError({
      status: typeof p.status === "number" ? p.status : status,
      title: typeof p.title === "string" ? p.title : statusText || `HTTP ${status}`,
      detail: typeof p.detail === "string" ? p.detail : undefined,
      type: typeof p.type === "string" ? p.type : undefined,
      errors,
      ...(retryAfter !== undefined ? { retryAfter } : {}),
    });
  }
  return new ApiError({ status, title: statusText || `HTTP ${status}`, ...(retryAfter !== undefined ? { retryAfter } : {}) });
}

interface RequestOptions {
  method?: "GET" | "POST" | "PUT" | "PATCH" | "DELETE";
  body?: unknown;
  query?: Record<string, string | number | boolean | undefined | null>;
  signal?: AbortSignal;
  /** Login, register, invite lookup and the boot-time /me handle a 401 themselves. */
  noAuthRedirect?: boolean;
  /** Extra request headers (for example `Idempotency-Key`). */
  headers?: Record<string, string>;
}

function buildUrl(path: string, query?: RequestOptions["query"]): string {
  const params = new URLSearchParams();
  for (const [k, v] of Object.entries(query ?? {})) {
    if (v === undefined || v === null || v === "") continue;
    params.set(k, String(v));
  }
  const qs = params.toString();
  return `${path}${qs ? `?${qs}` : ""}`;
}

/** `path` is the full path below the origin, e.g. `/api/v1/me`. */
export async function request<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const method = opts.method ?? "GET";
  const headers: Record<string, string> = { Accept: "application/json, application/problem+json" };
  if (opts.body !== undefined) headers["Content-Type"] = "application/json";
  Object.assign(headers, opts.headers);
  if (method !== "GET") {
    const xsrf = readCookie("XSRF-TOKEN");
    if (xsrf) headers["X-XSRF-TOKEN"] = xsrf;
  }
  const init: RequestInit = {
    method,
    headers,
    credentials: "same-origin",
    ...(opts.body !== undefined ? { body: JSON.stringify(opts.body) } : {}),
    ...(opts.signal ? { signal: opts.signal } : {}),
  };
  let res: Response;
  try {
    res = await fetch(buildUrl(path, opts.query), init);
  } catch (e) {
    if (isAbort(e)) throw e;
    throw new ApiError({ status: 0, title: "Network error", detail: "The control plane could not be reached." });
  }
  if (res.status === 204) return undefined as T;
  let body: unknown;
  const text = await res.text();
  if (text) {
    try {
      body = JSON.parse(text);
    } catch {
      body = undefined;
    }
  }
  if (!res.ok) {
    const ra = Number.parseInt(res.headers.get("Retry-After") ?? "", 10);
    if (res.status === 401 && !opts.noAuthRedirect) notifyUnauthorized();
    throw problemFrom(res.status, res.statusText, body, Number.isFinite(ra) && ra >= 0 ? ra : undefined);
  }
  return body as T;
}

type Q = Record<string, string | number | boolean | undefined | null>;
const sig = (signal?: AbortSignal) => (signal ? { signal } : {});

export const api = {
  health: () => request<{ status: string; version: string }>("/health/live"),
  // ---- accounts ----
  register: (body: RegisterRequest) => request<Me>(`${API}/auth/register`, { method: "POST", body, noAuthRedirect: true }),
  getSetupStatus: (signal?: AbortSignal) => request<SetupStatus>(`${API}/auth/setup`, { noAuthRedirect: true, ...sig(signal) }),
  resetPassword: (body: { token: string; newPassword: string }) =>
    request<void>(`${API}/auth/password-reset`, { method: "POST", body, noAuthRedirect: true }),
  login: (body: LoginRequest) => request<Me | SecondFactorNeeded>(`${API}/auth/login`, { method: "POST", body, noAuthRedirect: true }),
  loginSecondFactor: (body: { code: string } | { recoveryCode: string }) =>
    request<Me>(`${API}/auth/login/totp`, { method: "POST", body, noAuthRedirect: true }),
  getPasskeyLoginOptions: () => request<PasskeyRequestOptions>(`${API}/auth/login/passkey/options`, { method: "POST", noAuthRedirect: true }),
  loginPasskey: (credential: PasskeyCredential) =>
    request<Me>(`${API}/auth/login/passkey`, { method: "POST", body: { credential }, noAuthRedirect: true }),
  listPasskeys: (signal?: AbortSignal) => request<Passkey[]>(`${API}/me/second-factor/passkeys`, sig(signal)),
  getPasskeyCreationOptions: () => request<PasskeyCreationOptions>(`${API}/me/second-factor/passkeys/options`, { method: "POST" }),
  addPasskey: (body: { name: string; credential: PasskeyCredential; code: string }) =>
    request<Passkey>(`${API}/me/second-factor/passkeys`, { method: "POST", body }),
  removePasskey: (id: string, code: string) =>
    request<void>(`${API}/me/second-factor/passkeys/${encodeURIComponent(id)}`, { method: "DELETE", body: { code } }),
  getTotp: (signal?: AbortSignal) => request<TotpStatus>(`${API}/auth/totp`, sig(signal)),
  enrolTotp: (body: { code?: string }) => request<TotpSecret>(`${API}/auth/totp/enrolment`, { method: "POST", body }),
  confirmTotp: (code: string) => request<RecoveryCodes>(`${API}/auth/totp/enrolment/confirm`, { method: "POST", body: { code } }),
  disableTotp: (body: { password?: string; code: string }) => request<void>(`${API}/auth/totp`, { method: "DELETE", body }),
  regenerateRecoveryCodes: (code: string) => request<RecoveryCodes>(`${API}/auth/totp/recovery-codes`, { method: "POST", body: { code } }),
  logout: () => request<void>(`${API}/auth/logout`, { method: "POST", noAuthRedirect: true }),
  changePassword: (body: PasswordChange) => request<void>(`${API}/auth/password`, { method: "POST", body }),
  listSsoProviders: (signal?: AbortSignal) => request<{ items: SsoProvider[] }>(`${API}/auth/providers`, { noAuthRedirect: true, ...sig(signal) }),
  listIdentities: (signal?: AbortSignal) => request<{ items: SsoIdentity[]; hasPassword: boolean }>(`${API}/auth/identities`, sig(signal)),
  linkIdentity: (providerId: string) => request<{ redirectUrl: string }>(`${API}/auth/identities/${seg(providerId)}/link`, { method: "POST" }),
  unlinkIdentity: (id: string) => request<void>(`${API}/auth/identities/${seg(id)}`, { method: "DELETE" }),
  /** The boot-time call: a 401 is handled by the caller (redirect to /login), not the global listener. */
  getMe: (signal?: AbortSignal) => request<Me>(`${API}/me`, { noAuthRedirect: true, ...sig(signal) }),
  updateMe: (body: { displayName?: string; email?: string; currentPassword?: string }) => request<Me["user"]>(`${API}/me`, { method: "PATCH", body }),
  getInvite: (token: string, signal?: AbortSignal) =>
    request<InvitePreview>(`${API}/invites/${seg(token)}`, { noAuthRedirect: true, ...sig(signal) }),
  acceptInvite: (token: string) => request<Membership>(`${API}/invites/${seg(token)}`, { method: "POST" }),

  // ---- workspaces ----
  listWorkspaces: (q: Q = {}, signal?: AbortSignal) => request<MembershipPage>(`${API}/workspaces`, { query: q, ...sig(signal) }),
  createWorkspace: (body: WorkspaceCreate) => request<Workspace>(`${API}/workspaces`, { method: "POST", body }),
  listMembers: (ws: string, q: Q = {}, signal?: AbortSignal) => request<MemberPage>(`${wsBase(ws)}/members`, { query: q, ...sig(signal) }),
  updateMember: (ws: string, userId: string, role: Role) =>
    request<Member>(`${wsBase(ws)}/members/${seg(userId)}`, { method: "PATCH", body: { role } }),
  removeMember: (ws: string, userId: string) => request<void>(`${wsBase(ws)}/members/${seg(userId)}`, { method: "DELETE" }),
  getSettings: (ws: string, signal?: AbortSignal) => request<WorkspaceSettings>(`${wsBase(ws)}/settings`, sig(signal)),
  renameWorkspace: (ws: string, name: string) => request<Workspace>(wsBase(ws), { method: "PATCH", body: { name } }),
  deleteWorkspace: (ws: string, confirmName: string) => request<void>(wsBase(ws), { method: "DELETE", body: { confirmName } }),
  updateSettings: (ws: string, body: Partial<Pick<WorkspaceSettings, "requireSecondApprover" | "payloadMinRole" | "requireSso" | "requireMfa" | "modelProposals">>) =>
    request<WorkspaceSettings>(`${wsBase(ws)}/settings`, { method: "PATCH", body }),
  // ---- SCIM provisioning ----
  listScimTokens: (ws: string, signal?: AbortSignal) => request<{ items: ScimToken[] }>(`${wsBase(ws)}/scim/tokens`, sig(signal)),
  createScimToken: (ws: string) => request<ScimTokenCreated>(`${wsBase(ws)}/scim/tokens`, { method: "POST" }),
  revokeScimToken: (ws: string, id: string) => request<void>(`${wsBase(ws)}/scim/tokens/${seg(id)}`, { method: "DELETE" }),
  listScimGroupRoles: (ws: string, signal?: AbortSignal) => request<{ items: ScimGroupRole[] }>(`${wsBase(ws)}/scim/group-roles`, sig(signal)),
  setScimGroupRole: (ws: string, groupId: string, role: ApiKeyRole | null) =>
    request<ScimGroupRole>(`${wsBase(ws)}/scim/group-roles`, { method: "PUT", body: { groupId, role } }),
  listInvites: (ws: string, signal?: AbortSignal) => request<{ items: Invite[] }>(`${wsBase(ws)}/invites`, sig(signal)),
  createInvite: (ws: string, body: InviteCreate) => request<InviteCreated>(`${wsBase(ws)}/invites`, { method: "POST", body }),
  revokeInvite: (ws: string, id: string) => request<void>(`${wsBase(ws)}/invites/${seg(id)}`, { method: "DELETE" }),
  listApiKeys: (ws: string, q: Q = {}, signal?: AbortSignal) => request<ApiKeyPage>(`${wsBase(ws)}/api-keys`, { query: q, ...sig(signal) }),
  createApiKey: (ws: string, body: ApiKeyCreate) => request<ApiKeyCreated>(`${wsBase(ws)}/api-keys`, { method: "POST", body }),
  revokeApiKey: (ws: string, id: string) => request<void>(`${wsBase(ws)}/api-keys/${seg(id)}`, { method: "DELETE" }),
  listWebhooks: (ws: string, signal?: AbortSignal) => request<WebhookPage>(`${wsBase(ws)}/webhooks`, sig(signal)),
  createWebhook: (ws: string, body: WebhookCreate) => request<WebhookCreated>(`${wsBase(ws)}/webhooks`, { method: "POST", body }),
  updateWebhook: (ws: string, id: string, body: { enabled: boolean }) =>
    request<Webhook>(`${wsBase(ws)}/webhooks/${seg(id)}`, { method: "PATCH", body }),
  deleteWebhook: (ws: string, id: string) => request<void>(`${wsBase(ws)}/webhooks/${seg(id)}`, { method: "DELETE" }),
  testWebhook: (ws: string, id: string) => request<{ deliveryId: string }>(`${wsBase(ws)}/webhooks/${seg(id)}/test`, { method: "POST" }),
  listWebhookDeliveries: (ws: string, id: string, signal?: AbortSignal) =>
    request<WebhookDeliveryPage>(`${wsBase(ws)}/webhooks/${seg(id)}/deliveries`, sig(signal)),
  listAccessTokens: (ws: string, q: Q = {}, signal?: AbortSignal) =>
    request<AccessTokenPage>(`${wsBase(ws)}/tokens`, { query: q, ...sig(signal) }),
  createAccessToken: (ws: string, body: AccessTokenCreate) => request<AccessTokenCreated>(`${wsBase(ws)}/tokens`, { method: "POST", body }),
  revokeAccessToken: (ws: string, id: string) => request<void>(`${wsBase(ws)}/tokens/${seg(id)}`, { method: "DELETE" }),
  listAuditEvents: (ws: string, q: Q = {}, signal?: AbortSignal) =>
    request<AuditEventPage>(`${wsBase(ws)}/audit-events`, { query: q, ...sig(signal) }),
  verifyAuditChain: (ws: string) => request<AuditVerification>(`${wsBase(ws)}/audit-events/verification`, { method: "POST" }),

  // ---- clusters and Kafka inspection ----
  listClusters: (ws: string, q: Q = {}, signal?: AbortSignal) => request<ClusterPage>(`${wsBase(ws)}/clusters`, { query: q, ...sig(signal) }),
  createCluster: (ws: string, body: ClusterCreate) => request<Cluster>(`${wsBase(ws)}/clusters`, { method: "POST", body }),
  getCluster: (ws: string, id: string, signal?: AbortSignal) => request<Cluster>(`${wsBase(ws)}/clusters/${seg(id)}`, sig(signal)),
  updateCluster: (ws: string, id: string, body: ClusterUpdate) =>
    request<Cluster>(`${wsBase(ws)}/clusters/${seg(id)}`, { method: "PATCH", body }),
  deleteCluster: (ws: string, id: string) => request<void>(`${wsBase(ws)}/clusters/${seg(id)}`, { method: "DELETE" }),
  testConnection: (ws: string, id: string) =>
    request<ConnectionTest>(`${wsBase(ws)}/clusters/${seg(id)}/test-connection`, { method: "POST" }),
  listTopics: (ws: string, id: string, q: { cursor?: string; limit?: number; q?: string; includeInternal?: boolean } = {}, signal?: AbortSignal) =>
    request<TopicSummaryPage>(`${wsBase(ws)}/clusters/${seg(id)}/topics`, { query: q, ...sig(signal) }),
  createTopic: (ws: string, id: string, body: { name: string; partitions: number; replicationFactor: number; configs: Record<string, string>; confirmTopic?: string }) =>
    request<TopicSummaryPage["items"][number]>(`${wsBase(ws)}/clusters/${seg(id)}/topics`, { method: "POST", body }),
  getTopic: (ws: string, id: string, topic: string, signal?: AbortSignal) =>
    request<TopicDetail>(`${wsBase(ws)}/clusters/${seg(id)}/topics/${seg(topic)}`, sig(signal)),
  browseEvents: (ws: string, id: string, topic: string, q: EventQuery, signal?: AbortSignal) =>
    request<EventPage>(`${wsBase(ws)}/clusters/${seg(id)}/topics/${seg(topic)}/events`, { query: { ...q }, ...sig(signal) }),
  listGroups: (ws: string, id: string, q: { cursor?: string; limit?: number } = {}, signal?: AbortSignal) =>
    request<ConsumerGroupSummaryPage>(`${wsBase(ws)}/clusters/${seg(id)}/consumer-groups`, { query: q, ...sig(signal) }),
  getGroup: (ws: string, id: string, groupId: string, signal?: AbortSignal) =>
    request<ConsumerGroupDetail>(`${wsBase(ws)}/clusters/${seg(id)}/consumer-groups/${seg(groupId)}`, sig(signal)),

  // ---- DLQs, replay and the lab (contract v0.5.0) ----
  putTopicSettings: (ws: string, id: string, topic: string, body: TopicSettings) =>
    request<TopicSettings>(`${wsBase(ws)}/clusters/${seg(id)}/topics/${seg(topic)}/settings`, { method: "PUT", body }),
  listDlqs: (ws: string, id: string, signal?: AbortSignal) =>
    request<{ items: TopicSummary[] }>(`${wsBase(ws)}/clusters/${seg(id)}/dlqs`, sig(signal)),
  listReplays: (ws: string, q: { cursor?: string; limit?: number; status?: ReplayStatus } = {}, signal?: AbortSignal) =>
    request<ReplayJobPage>(`${wsBase(ws)}/replays`, { query: q, ...sig(signal) }),
  createReplay: (ws: string, body: ReplayCreate, idempotencyKey: string) =>
    request<ReplayJob>(`${wsBase(ws)}/replays`, { method: "POST", body, headers: { "Idempotency-Key": idempotencyKey } }),
  getReplay: (ws: string, id: string, signal?: AbortSignal) => request<ReplayJob>(`${wsBase(ws)}/replays/${seg(id)}`, sig(signal)),
  approveReplay: (ws: string, id: string, confirmTopic?: string) =>
    request<ReplayJob>(`${wsBase(ws)}/replays/${seg(id)}/approve`, {
      method: "POST",
      ...(confirmTopic !== undefined ? { body: { confirmTopic } } : {}),
    }),
  rejectReplay: (ws: string, id: string) => request<ReplayJob>(`${wsBase(ws)}/replays/${seg(id)}/reject`, { method: "POST" }),
  cancelReplay: (ws: string, id: string) => request<ReplayJob>(`${wsBase(ws)}/replays/${seg(id)}/cancel`, { method: "POST" }),
  listOffsetResets: (ws: string, q: { cursor?: string; limit?: number; status?: OffsetResetStatus } = {}, signal?: AbortSignal) =>
    request<OffsetResetPage>(`${wsBase(ws)}/offset-resets`, { query: q, ...sig(signal) }),
  createOffsetReset: (ws: string, body: OffsetResetCreate, idempotencyKey: string) =>
    request<OffsetReset>(`${wsBase(ws)}/offset-resets`, { method: "POST", body, headers: { "Idempotency-Key": idempotencyKey } }),
  getOffsetReset: (ws: string, id: string, signal?: AbortSignal) => request<OffsetReset>(`${wsBase(ws)}/offset-resets/${seg(id)}`, sig(signal)),
  approveOffsetReset: (ws: string, id: string, confirmGroup?: string) =>
    request<OffsetReset>(`${wsBase(ws)}/offset-resets/${seg(id)}/approve`, {
      method: "POST",
      ...(confirmGroup !== undefined ? { body: { confirmGroup } } : {}),
    }),
  rejectOffsetReset: (ws: string, id: string) => request<OffsetReset>(`${wsBase(ws)}/offset-resets/${seg(id)}/reject`, { method: "POST" }),
  cancelOffsetReset: (ws: string, id: string) => request<OffsetReset>(`${wsBase(ws)}/offset-resets/${seg(id)}/cancel`, { method: "POST" }),
  listExperiments: (ws: string, signal?: AbortSignal) => request<ExperimentCatalogue>(`${wsBase(ws)}/lab/experiments`, sig(signal)),
  listLabRuns: (ws: string, q: { cursor?: string; limit?: number } = {}, signal?: AbortSignal) =>
    request<LabRunPage>(`${wsBase(ws)}/lab/runs`, { query: q, ...sig(signal) }),
  startLabRun: (ws: string, body: LabRunCreate) => request<LabRun>(`${wsBase(ws)}/lab/runs`, { method: "POST", body }),
  getLabRun: (ws: string, id: string, signal?: AbortSignal) => request<LabRun>(`${wsBase(ws)}/lab/runs/${seg(id)}`, sig(signal)),
  cancelLabRun: (ws: string, id: string) => request<LabRun>(`${wsBase(ws)}/lab/runs/${seg(id)}/cancel`, { method: "POST" }),

  // ---- diagnostics ----
  listDiagnostics: (ws: string, id: string, q: { cursor?: string; limit?: number } = {}, signal?: AbortSignal) =>
    request<DiagnosticReportList>(`${wsBase(ws)}/clusters/${seg(id)}/diagnostics`, { query: q, ...sig(signal) }),
  startDiagnostics: (ws: string, id: string) =>
    request<DiagnosticReportSummary>(`${wsBase(ws)}/clusters/${seg(id)}/diagnostics`, { method: "POST" }),
  getDiagnosticReport: (ws: string, id: string, reportId: string, signal?: AbortSignal) =>
    request<DiagnosticReport>(`${wsBase(ws)}/clusters/${seg(id)}/diagnostics/${seg(reportId)}`, sig(signal)),
  planProposal: (ws: string, reportId: string) =>
    request<ReplayJob>(`${wsBase(ws)}/diagnostics/reports/${seg(reportId)}/proposal/plan`, { method: "POST" }),
  planOffsetResetProposal: (ws: string, reportId: string) =>
    request<OffsetReset>(`${wsBase(ws)}/diagnostics/reports/${seg(reportId)}/proposal/offset-reset`, { method: "POST" }),
  dismissProposal: (ws: string, reportId: string) =>
    request<void>(`${wsBase(ws)}/diagnostics/reports/${seg(reportId)}/proposal/dismiss`, { method: "POST" }),
};

export const streamUrl = (ws: string, clusterId: string) => `${wsBase(ws)}/clusters/${seg(clusterId)}/stream`;
