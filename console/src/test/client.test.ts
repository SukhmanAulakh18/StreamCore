import { afterEach, describe, expect, it, vi } from "vitest";
import { api, ApiError } from "@/api/client";
import { json, mockFetch, problem } from "./helpers";

afterEach(() => vi.unstubAllGlobals());

describe("api client", () => {
  it("uses the local workspace base path and drops empty query values", async () => {
    const f = mockFetch(() => json({ items: [], nextCursor: null }));
    await api.listTopics("local", "abc", { q: "", includeInternal: true, limit: 10 });
    const url = new URL(String(f.mock.calls[0]![0]), "http://x");
    expect(url.pathname).toBe("/api/v1/workspaces/local/clusters/abc/topics");
    expect(url.searchParams.get("includeInternal")).toBe("true");
    expect(url.searchParams.has("q")).toBe(false);
  });

  it("parses RFC 9457 problems with field errors", async () => {
    mockFetch(() =>
      problem(400, "Validation failed", { detail: "bad", errors: [{ field: "name", message: "must not be blank" }] }),
    );
    const err = await api.createCluster("local", { name: "", bootstrapServers: "x" }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    const e = err as ApiError;
    expect(e.status).toBe(400);
    expect(e.title).toBe("Validation failed");
    expect(e.detail).toBe("bad");
    expect(e.fieldMessage("name")).toBe("must not be blank");
    expect(e.fieldMessage("other")).toBeUndefined();
  });

  it("falls back to the status line for non-problem bodies and network failures", async () => {
    vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(new Response("<html>", { status: 500, statusText: "Server Error" }))));
    const e1 = (await api.listClusters("local").catch((e: unknown) => e)) as ApiError;
    expect(e1.status).toBe(500);
    expect(e1.title).toBe("Server Error");
    vi.stubGlobal("fetch", vi.fn(() => Promise.reject(new TypeError("fail"))));
    const e2 = (await api.listClusters("local").catch((e: unknown) => e)) as ApiError;
    expect(e2.status).toBe(0);
  });

  it("passes the AbortSignal and rethrows aborts untouched", async () => {
    const ac = new AbortController();
    vi.stubGlobal("fetch", vi.fn((_u: string, init: RequestInit) => new Promise((_r, rej) => init.signal!.addEventListener("abort", () => rej(new DOMException("x", "AbortError"))))));
    const p = api.listClusters("local", {}, ac.signal);
    ac.abort();
    await expect(p).rejects.toMatchObject({ name: "AbortError" });
  });

  it("returns undefined for 204", async () => {
    mockFetch(() => json(null, 204));
    await expect(api.deleteCluster("local", "id")).resolves.toBeUndefined();
  });
});
