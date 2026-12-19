import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render } from "@testing-library/react";
import type { ReactElement } from "react";
import { MemoryRouter, Route, Routes, useLocation } from "react-router";
import { vi } from "vitest";
import { TooltipProvider } from "@/components/ui/tooltip";
import { App } from "@/App";
import type { Me, Role } from "@/api/types";
import { WorkspaceContext } from "@/lib/workspace";

export function json(body: unknown, status = 200, contentType = "application/json"): Response {
  return new Response(status === 204 ? null : JSON.stringify(body), { status, headers: { "Content-Type": contentType } });
}
export const problem = (status: number, title: string, extra: Record<string, unknown> = {}) =>
  json({ type: "about:blank", title, status, ...extra }, status, "application/problem+json");

type Handler = (url: URL, init: RequestInit) => Response | Promise<Response>;

/** Replace global fetch with a handler; returns the mock so calls can be inspected. */
export function mockFetch(handler: Handler) {
  const fn = vi.fn((input: RequestInfo | URL, init?: RequestInit) => Promise.resolve(handler(new URL(String(input), "http://localhost"), init ?? {})));
  vi.stubGlobal("fetch", fn);
  return fn;
}

export function renderRoute(ui: ReactElement, path: string, route: string) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 0 }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <TooltipProvider>
        <MemoryRouter initialEntries={[path]}>
          <Routes>
            <Route path={route} element={ui} />
          </Routes>
        </MemoryRouter>
      </TooltipProvider>
    </QueryClientProvider>,
  );
}

export class FakeEventSource {
  static instances: FakeEventSource[] = [];
  static readonly CLOSED = 2;
  readonly CLOSED = 2;
  readyState = 0;
  onopen: (() => void) | null = null;
  closed = false;
  listeners = new Map<string, ((e: Event) => void)[]>();
  constructor(public url: string) {
    FakeEventSource.instances.push(this);
  }
  addEventListener(t: string, fn: (e: Event) => void) {
    this.listeners.set(t, [...(this.listeners.get(t) ?? []), fn]);
  }
  close() {
    this.closed = true;
    this.readyState = 2;
  }
  emit(type: string, data?: unknown) {
    const ev = data === undefined ? new Event(type) : new MessageEvent(type, { data: typeof data === "string" ? data : JSON.stringify(data) });
    for (const fn of this.listeners.get(type) ?? []) fn(ev);
  }
}

function LocationProbe() {
  const l = useLocation();
  return <div data-testid="location">{l.pathname + l.search}</div>;
}

/** The whole app in a MemoryRouter; `screen.getByTestId("location")` shows the current URL. */
export function renderApp(path: string) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: 0 }, mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <MemoryRouter initialEntries={[path]}>
        <LocationProbe />
        <App />
      </MemoryRouter>
    </QueryClientProvider>,
  );
}

export const user = { id: "u-1", email: "ada@example.com", displayName: "Ada Admin" };
export const ws = (slug: string, name = slug) => ({ id: `ws-${slug}`, slug, name, createdAt: "2026-12-01T10:00:00Z" });
export const me = (role: Role = "owner", slugs: string[] = ["local"]): Me => ({
  user,
  workspaces: slugs.map((s) => ({ workspace: ws(s, s === "local" ? "Local" : s), role })),
});
export const calls = (f: ReturnType<typeof mockFetch>, method?: string) =>
  f.mock.calls
    .map((c) => ({ url: new URL(String(c[0]), "http://localhost"), init: (c[1] ?? {}) as RequestInit }))
    .filter((c) => (method ? (c.init.method ?? "GET") === method : true));
export const headerOf = (init: RequestInit, name: string): string | undefined => (init.headers as Record<string, string> | undefined)?.[name];

/** Route table keyed `"METHOD /exact/path"`; unknown routes answer 404 so missing mocks are loud. */
export function mockApi(table: Record<string, Response | Handler>) {
  return mockFetch((url, init) => {
    const h = table[`${init.method ?? "GET"} ${url.pathname}`];
    if (h === undefined) return problem(404, `unmocked ${init.method ?? "GET"} ${url.pathname}`);
    return typeof h === "function" ? h(url, init) : h.clone();
  });
}

/** Like renderRoute, with the caller's workspace role in context (hides controls the way the app does). */
export function renderAs(role: Role, ui: ReactElement, path: string, route: string) {
  return renderRoute(<WorkspaceContext.Provider value={{ slug: "local", name: "Local", role }}>{ui}</WorkspaceContext.Provider>, path, route);
}
