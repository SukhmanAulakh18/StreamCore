import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { EventPage, TopicSummary } from "@/api/types";
import { EventBrowser } from "@/components/EventBrowser";
import { ClustersPage } from "@/pages/ClustersPage";
import { DlqsPage } from "@/pages/DlqsPage";
import { TopicPage } from "@/pages/TopicPage";
import { event, pl, prod, sandbox } from "./fixtures";
import { calls, json, mockApi, mockFetch, renderAs, renderRoute } from "./helpers";

afterEach(() => {
  vi.unstubAllGlobals();
  delete (window as unknown as Record<string, unknown>).__xss;
});

const body = (init: RequestInit) => JSON.parse(String(init.body)) as Record<string, unknown>;

describe("sandbox clusters", () => {
  it("shows a Sandbox badge only on sandbox clusters in the list", async () => {
    mockFetch(() => json({ items: [sandbox, prod], nextCursor: null }));
    renderRoute(<ClustersPage />, "/w/local", "/w/:ws");
    const row = (await screen.findByRole("link", { name: "demo" })).closest("tr")!;
    expect(within(row).getByText("Sandbox")).toBeInTheDocument();
    expect(within(screen.getByRole("link", { name: "payments-prod" }).closest("tr")!).queryByText("Sandbox")).toBeNull();
  });

  it("admin toggles the sandbox flag and PATCHes only isSandbox, with the explanation shown", async () => {
    const f = mockFetch((_u, init) => (init.method === "PATCH" ? json({ ...prod, isSandbox: true }) : json({ items: [prod], nextCursor: null })));
    renderAs("admin", <ClustersPage />, "/w/local", "/w/:ws");
    await userEvent.click(await screen.findByRole("button", { name: "Edit payments-prod" }));
    const dlg = await screen.findByRole("dialog");
    expect(within(dlg).getByText(/Mark only clusters whose consumers have no real side effects/)).toBeInTheDocument();
    await userEvent.click(within(dlg).getByLabelText("Sandbox cluster"));
    await userEvent.click(within(dlg).getByRole("button", { name: "Save" }));
    await waitFor(() => expect(calls(f, "PATCH")).toHaveLength(1));
    expect(body(calls(f, "PATCH")[0]!.init)).toEqual({ isSandbox: true });
  });

  it("register sends isSandbox only when ticked", async () => {
    const f = mockFetch((_u, init) => (init.method === "POST" ? json(sandbox, 201) : json({ items: [], nextCursor: null })));
    renderAs("admin", <ClustersPage />, "/w/local", "/w/:ws");
    await userEvent.click(await screen.findByRole("button", { name: "Register cluster" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.type(within(dlg).getByLabelText("Name"), "x");
    await userEvent.type(within(dlg).getByLabelText("Bootstrap servers"), "kafka:9092");
    await userEvent.click(within(dlg).getByLabelText("Sandbox cluster"));
    await userEvent.click(within(dlg).getByRole("button", { name: "Register" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(calls(f, "POST")[0]!.init)).toMatchObject({ name: "x", isSandbox: true });
  });

  it("hides the toggle from operators", async () => {
    mockFetch(() => json({ items: [prod], nextCursor: null }));
    renderAs("operator", <ClustersPage />, "/w/local", "/w/:ws");
    await screen.findByRole("link", { name: "payments-prod" });
    expect(screen.queryByRole("button", { name: "Edit payments-prod" })).toBeNull();
    expect(screen.queryByLabelText("Sandbox cluster")).toBeNull();
  });
});

const topic = (name: string, dlq: TopicSummary["dlq"]): TopicSummary => ({ name, partitionCount: 1, replicationFactor: 1, internal: false, messageCount: 5, dlq });

describe("DLQs", () => {
  it("lists DLQ topics with their source", async () => {
    mockApi({ "GET /api/v1/workspaces/local/clusters/c1/dlqs": json({ items: [topic("a.dlq", "convention"), topic("b", "marked")] }) });
    renderRoute(<DlqsPage />, "/w/local/clusters/c1/dlqs", "/w/:ws/clusters/:clusterId/dlqs");
    const a = (await screen.findByRole("link", { name: "a.dlq" })).closest("tr")!;
    expect(within(a).getByText("convention")).toBeInTheDocument();
    expect(within(screen.getByRole("link", { name: "b" }).closest("tr")!).getByText("marked")).toBeInTheDocument();
  });

  const topicApi = (dlq: TopicSummary["dlq"]) =>
    mockApi({
      "GET /api/v1/workspaces/local/clusters/c1/topics/orders.dlq": json({ name: "orders.dlq", internal: false, partitions: [], configs: {} }),
      "GET /api/v1/workspaces/local/clusters/c1/topics": json({ items: [topic("orders.dlq", dlq)], nextCursor: null }),
      "PUT /api/v1/workspaces/local/clusters/c1/topics/orders.dlq/settings": (_u, init) => json(body(init)),
    });
  const show = (role: "admin" | "operator") =>
    renderAs(role, <TopicPage />, "/w/local/clusters/c1/topics/orders.dlq", "/w/:ws/clusters/:clusterId/topics/:topic");

  it("shows a DLQ badge and PUTs true, false and null from the admin controls", async () => {
    const f = topicApi("convention");
    show("admin");
    expect(await screen.findByText("DLQ (by name)")).toBeInTheDocument();
    for (const [name, want] of [["Mark as DLQ", true], ["Mark as not a DLQ", false], ["Use naming convention", null]] as const) {
      const before = calls(f, "PUT").length;
      await userEvent.click(screen.getByRole("button", { name }));
      await waitFor(() => expect(calls(f, "PUT")).toHaveLength(before + 1));
      expect(body(calls(f, "PUT").at(-1)!.init)).toEqual({ dlq: want });
    }
  });

  it("hides the marking controls from operators", async () => {
    topicApi("marked");
    show("operator");
    expect(await screen.findByText("DLQ (marked)")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Mark as DLQ" })).toBeNull();
  });
});

const dlqEvent = (extra = {}) =>
  event(7, {
    dlq: { exceptionMessage: "boom <img src=x onerror=\"window.__xss=1\">", exceptionClass: "java.lang.IllegalStateException", originalTopic: "orders", originalPartition: 3, originalOffset: 42 },
    ...extra,
  });
const page = (items = [dlqEvent()]): EventPage => ({ items, partition: 0, startOffset: 0, endOffset: 100, nextOffset: null, scanned: items.length, scanLimitReached: false });
const parts = [{ partition: 0, leader: 1, replicas: [1], inSyncReplicas: [1], startOffset: 0, endOffset: 100 }];

describe("DLQ events", () => {
  const browse = async (role: "operator" | "viewer" = "operator") => {
    mockApi({
      "GET /api/v1/workspaces/local/clusters/c1/topics/orders.dlq/events": json(page()),
      "GET /api/v1/workspaces/local/clusters": json({ items: [sandbox], nextCursor: null }),
    });
    renderAs(role, <EventBrowser ws="local" clusterId="c1" topic="orders.dlq" partitions={parts} />, "/", "/");
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    await userEvent.click(await screen.findByRole("button", { name: "Open event at offset 7" }));
    return screen.findByRole("dialog");
  };

  it("shows an error indicator and the decoded error as text, never markup", async () => {
    const dlg = await browse();
    expect(screen.getByText("error")).toBeInTheDocument();
    expect(within(dlg).getByText('boom <img src=x onerror="window.__xss=1">')).toBeInTheDocument();
    expect(within(dlg).getByText("java.lang.IllegalStateException")).toBeInTheDocument();
    expect(within(dlg).getByText("orders / partition 3 / offset 42")).toBeInTheDocument();
    expect(document.body.querySelector("img")).toBeNull();
    expect((window as unknown as Record<string, unknown>).__xss).toBeUndefined();
  });

  it("Replay to original topic prefills the form: source is this DLQ event, target is the original topic", async () => {
    const dlg = await browse();
    await userEvent.click(within(dlg).getByRole("button", { name: "Replay to original topic" }));
    const form = await screen.findByRole("dialog", { name: "Replay events" });
    expect(within(form).getByLabelText("Source topic")).toHaveValue("orders.dlq");
    expect(within(form).getByLabelText("From offset")).toHaveValue(7);
    expect(within(form).getByLabelText("To offset (inclusive)")).toHaveValue(7);
    expect(within(form).getByLabelText("Target topic")).toHaveValue("orders");
    await waitFor(() => expect(within(form).getByLabelText("Target cluster")).toHaveValue("c-sandbox"));
  });

  it("viewers get no replay actions", async () => {
    const dlg = await browse("viewer");
    expect(within(dlg).queryByRole("button", { name: /Replay/ })).toBeNull();
    await userEvent.keyboard("{Escape}");
    expect(screen.queryByRole("button", { name: "Replay this page…" })).toBeNull();
  });

  it("text-only for an event without a DLQ error", async () => {
    mockFetch(() => json(page([event(1, { value: pl("<script>window.__xss=1</script>") })])));
    renderRoute(<EventBrowser ws="local" clusterId="c1" topic="t" partitions={parts} />, "/", "/");
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
    expect(await screen.findByText("<script>window.__xss=1</script>")).toBeInTheDocument();
    expect(screen.queryByText("error")).toBeNull();
  });
});
