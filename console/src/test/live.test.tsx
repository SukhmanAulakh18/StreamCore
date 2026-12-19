import { act, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { LivePage } from "@/pages/LivePage";
import { FakeEventSource, renderRoute } from "./helpers";

beforeEach(() => {
  FakeEventSource.instances = [];
  vi.stubGlobal("EventSource", FakeEventSource);
});
afterEach(() => vi.unstubAllGlobals());

const sample = (lag: number, rps: number | null) => ({
  at: "2026-12-01T10:00:00Z",
  groups: [{ groupId: "g1", totalLag: lag }],
  topics: [{ name: "orders", endOffsetSum: 100, recordsPerSecond: rps }],
});

describe("live page", () => {
  it("subscribes, renders samples into tables with sparklines, and closes on unmount", () => {
    const { unmount } = renderRoute(<LivePage />, "/w/local/clusters/c1/live", "/w/:ws/clusters/:clusterId/live");
    const es = FakeEventSource.instances[0]!;
    expect(es.url).toBe("/api/v1/workspaces/local/clusters/c1/stream");
    expect(screen.getByText("Connecting")).toBeInTheDocument();
    act(() => es.emit("sample", sample(1200, null)));
    act(() => es.emit("sample", sample(900, 12.34)));
    expect(screen.getByText("Live")).toBeInTheDocument();
    expect(screen.getByText("g1")).toBeInTheDocument();
    expect(screen.getByText("900")).toBeInTheDocument();
    expect(screen.getByText("12.3")).toBeInTheDocument();
    expect(screen.getByRole("img", { name: /Total lag for group g1, last 2 samples/ })).toBeInTheDocument();
    expect(screen.getByRole("img", { name: /Records per second for topic orders/ })).toBeInTheDocument();
    unmount();
    expect(es.closed).toBe(true);
  });

  it("shows a server error event and a reconnecting state", () => {
    renderRoute(<LivePage />, "/w/local/clusters/c1/live", "/w/:ws/clusters/:clusterId/live");
    const es = FakeEventSource.instances[0]!;
    act(() => es.emit("error", { type: "about:blank", title: "Kafka unavailable", status: 502, detail: "Timed out" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Kafka unavailable");
    act(() => es.emit("error")); // browser connection failure, no data
    expect(screen.getByText("Reconnecting")).toBeInTheDocument();
  });
});
