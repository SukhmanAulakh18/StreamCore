import type {
  Cluster,
  ClusterCreate,
  ClusterPage,
  ConnectionTest,
  ConsumerGroupDetail,
  ConsumerGroupSummaryPage,
  EventPage,
  EventQuery,
  Problem,
  ProblemField,
  TopicDetail,
  TopicSummaryPage,
} from "./types";

export const BASE = "/api/v1/workspaces/local";

/** An RFC 9457 problem (or a transport failure) as a typed error. */
export class ApiError extends Error {
  readonly status: number;
  readonly title: string;
  readonly detail: string | undefined;
  readonly type: string | undefined;
  readonly fieldErrors: ProblemField[];

  constructor(init: { status: number; title: string; detail?: string; type?: string; errors?: ProblemField[] }) {
    super(init.detail ? `${init.title}: ${init.detail}` : init.title);
    this.name = "ApiError";
    this.status = init.status;
    this.title = init.title;
    this.detail = init.detail;
    this.type = init.type;
    this.fieldErrors = init.errors ?? [];
  }

  /** First message for a request field, if the server reported one. */
  fieldMessage(field: string): string | undefined {
    return this.fieldErrors.find((e) => e.field === field)?.message;
  }
}

export function isAbort(e: unknown): boolean {
  return e instanceof DOMException && e.name === "AbortError";
}

function problemFrom(status: number, statusText: string, body: unknown): ApiError {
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
    });
  }
  return new ApiError({ status, title: statusText || `HTTP ${status}` });
}

interface RequestOptions {
  method?: "GET" | "POST" | "PATCH" | "DELETE";
  body?: unknown;
  query?: Record<string, string | number | boolean | undefined | null>;
  signal?: AbortSignal;
}

function buildUrl(path: string, query?: RequestOptions["query"]): string {
  const params = new URLSearchParams();
  for (const [k, v] of Object.entries(query ?? {})) {
    if (v === undefined || v === null || v === "") continue;
    params.set(k, String(v));
  }
  const qs = params.toString();
  return `${BASE}${path}${qs ? `?${qs}` : ""}`;
}

export async function request<T>(path: string, opts: RequestOptions = {}): Promise<T> {
  const init: RequestInit = {
    method: opts.method ?? "GET",
    headers: { Accept: "application/json, application/problem+json", ...(opts.body !== undefined ? { "Content-Type": "application/json" } : {}) },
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
  if (!res.ok) throw problemFrom(res.status, res.statusText, body);
  return body as T;
}

const seg = encodeURIComponent;

export const api = {
  listClusters: (q: { cursor?: string; limit?: number } = {}, signal?: AbortSignal) =>
    request<ClusterPage>("/clusters", { query: q, ...(signal ? { signal } : {}) }),
  createCluster: (body: ClusterCreate) => request<Cluster>("/clusters", { method: "POST", body }),
  getCluster: (id: string, signal?: AbortSignal) => request<Cluster>(`/clusters/${seg(id)}`, signal ? { signal } : {}),
  deleteCluster: (id: string) => request<void>(`/clusters/${seg(id)}`, { method: "DELETE" }),
  testConnection: (id: string) => request<ConnectionTest>(`/clusters/${seg(id)}/test-connection`, { method: "POST" }),
  listTopics: (
    id: string,
    q: { cursor?: string; limit?: number; q?: string; includeInternal?: boolean } = {},
    signal?: AbortSignal,
  ) => request<TopicSummaryPage>(`/clusters/${seg(id)}/topics`, { query: q, ...(signal ? { signal } : {}) }),
  getTopic: (id: string, topic: string, signal?: AbortSignal) =>
    request<TopicDetail>(`/clusters/${seg(id)}/topics/${seg(topic)}`, signal ? { signal } : {}),
  browseEvents: (id: string, topic: string, q: EventQuery, signal?: AbortSignal) =>
    request<EventPage>(`/clusters/${seg(id)}/topics/${seg(topic)}/events`, {
      query: { ...q },
      ...(signal ? { signal } : {}),
    }),
  listGroups: (id: string, q: { cursor?: string; limit?: number } = {}, signal?: AbortSignal) =>
    request<ConsumerGroupSummaryPage>(`/clusters/${seg(id)}/consumer-groups`, {
      query: q,
      ...(signal ? { signal } : {}),
    }),
  getGroup: (id: string, groupId: string, signal?: AbortSignal) =>
    request<ConsumerGroupDetail>(`/clusters/${seg(id)}/consumer-groups/${seg(groupId)}`, signal ? { signal } : {}),
};

export const streamUrl = (clusterId: string) => `${BASE}/clusters/${seg(clusterId)}/stream`;
