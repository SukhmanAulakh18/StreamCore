import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { EventPage, ReplayJob } from "@/api/types";
import { EventBrowser } from "@/components/EventBrowser";
import { ReplayJobPage } from "@/pages/ReplayJobPage";
import { ReplaysPage } from "@/pages/ReplaysPage";
import { event, job, pl, prod, sandbox, user } from "./fixtures";
import { calls, headerOf, json, mockApi, problem, renderAs } from "./helpers";

afterEach(() => {
  vi.unstubAllGlobals();
  delete (window as unknown as Record<string, unknown>).__xss;
});

const W = "/api/v1/workspaces/local";
const body = (init: RequestInit) => JSON.parse(String(init.body)) as Record<string, unknown>;
const clusters = json({ items: [prod, sandbox], nextCursor: null });
const parts = [{ partition: 0, leader: 1, replicas: [1], inSyncReplicas: [1], startOffset: 0, endOffset: 100 }];
const page: EventPage = { items: [event(3), event(4), event(5)], partition: 0, startOffset: 0, endOffset: 100, nextOffset: null, scanned: 3, scanLimitReached: false };

describe("replay form", () => {
  const open = async () => {
    await userEvent.click(await screen.findByRole("button", { name: "Replay this page…" }));
    return screen.findByRole("dialog", { name: "Replay events" });
  };
  const setup = (post: (n: number) => Response) => {
    let n = 0;
    const f = mockApi({
      [`GET ${W}/clusters/c-sandbox/topics/orders.dlq/events`]: json(page),
      [`GET ${W}/clusters`]: clusters,
      [`POST ${W}/replays`]: () => post(n++),
    });
    renderAs("operator", <EventBrowser ws="local" clusterId="c-sandbox" topic="orders.dlq" partitions={parts} />, "/", "*");
    return f;
  };
  const browse = async () => {
    await userEvent.click(screen.getByRole("button", { name: "Browse" }));
  };

  it("prefills the range from the page, lists sandboxes first with labels, and sends the body", async () => {
    const f = mockApi({
      [`GET ${W}/clusters/c-sandbox/topics/orders.dlq/events`]: json(page),
      [`GET ${W}/clusters`]: clusters,
      [`POST ${W}/replays`]: json(job(), 201),
    });
    renderAs("operator", <EventBrowser ws="local" clusterId="c-sandbox" topic="orders.dlq" partitions={parts} />, "/", "*");
    await browse();
    const dlg = await open();
    expect(within(dlg).getByLabelText("Source topic")).toHaveValue("orders.dlq");
    expect(within(dlg).getByLabelText("From offset")).toHaveValue(3);
    expect(within(dlg).getByLabelText("To offset (inclusive)")).toHaveValue(5);
    await waitFor(() => expect(within(dlg).getAllByRole("option")).toHaveLength(2));
    expect(within(dlg).getAllByRole("option").map((o) => o.textContent)).toEqual(["demo (Sandbox)", "payments-prod (Production)"]);
    await userEvent.type(within(dlg).getByLabelText("Target topic"), "orders");
    await userEvent.click(within(dlg).getByRole("button", { name: "Create plan" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    const post = calls(f, "POST")[0]!;
    expect(body(post.init)).toEqual({
      source: { clusterId: "c-sandbox", topic: "orders.dlq", partition: 0, fromOffset: 3, toOffset: 5 },
      target: { clusterId: "c-sandbox", topic: "orders" },
      options: { keepKeys: true, keepHeaders: true, keepTimestamps: false, recordsPerSecond: 500, maxRecords: 100000 },
    });
    expect(headerOf(post.init, "Idempotency-Key")).toMatch(/^[0-9a-f-]{16,}$/);
  });

  it("reuses the Idempotency-Key when the same form retries, and draws a new one when reopened", async () => {
    const f = setup((n) => (n === 0 ? problem(502, "Kafka unavailable") : json(job(), 201)));
    await browse();
    let dlg = await open();
    await userEvent.type(within(dlg).getByLabelText("Target topic"), "t1");
    await userEvent.click(within(dlg).getByRole("button", { name: "Create plan" }));
    expect(await within(dlg).findByRole("alert")).toBeInTheDocument();
    await userEvent.click(within(dlg).getByRole("button", { name: "Create plan" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(2));
    const [a, b] = calls(f, "POST");
    expect(headerOf(a!.init, "Idempotency-Key")).toBe(headerOf(b!.init, "Idempotency-Key"));
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "Replay events" })).toBeNull());

    // Reopen after the dialog closed: a different form open means a different key.
    await browse();
    dlg = await open();
    await userEvent.type(within(dlg).getByLabelText("Target topic"), "t2");
    await userEvent.click(within(dlg).getByRole("button", { name: "Create plan" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(3));
    expect(headerOf(calls(f, "POST")[2]!.init, "Idempotency-Key")).not.toBe(headerOf(a!.init, "Idempotency-Key"));
  });

  it("flags a production target and refuses an inverted range or oversized options", async () => {
    setup(() => json(job(), 201));
    await browse();
    const dlg = await open();
    await waitFor(() => expect(within(dlg).getAllByRole("option")).toHaveLength(2));
    await userEvent.selectOptions(within(dlg).getByLabelText("Target cluster"), "c-prod");
    expect(within(dlg).getByText(/production cluster\. The replay needs an admin/)).toBeInTheDocument();
    await userEvent.type(within(dlg).getByLabelText("Target topic"), "orders");
    const create = within(dlg).getByRole("button", { name: "Create plan" });
    expect(create).toBeEnabled();
    const rps = within(dlg).getByLabelText("Records per second");
    await userEvent.clear(rps);
    await userEvent.type(rps, "10001");
    expect(create).toBeDisabled();
    await userEvent.clear(rps);
    await userEvent.type(rps, "10000");
    expect(create).toBeEnabled();
    const from = within(dlg).getByLabelText("From offset");
    await userEvent.clear(from);
    await userEvent.type(from, "9");
    expect(create).toBeDisabled();
    expect(within(dlg).getByText(/From offset must not be greater/)).toBeInTheDocument();
  });
});

describe("replay job page", () => {
  const show = (role: "viewer" | "operator" | "admin", j: ReplayJob, extra: Record<string, Response | ((u: URL, i: RequestInit) => Response)> = {}) => {
    const f = mockApi({ [`GET ${W}/replays/${j.id}`]: json(j), [`GET ${W}/clusters`]: clusters, ...extra });
    renderAs(role, <ReplayJobPage />, `/w/local/replays/${j.id}`, "/w/:ws/replays/:replayId");
    return f;
  };

  it("shows the plan with a PRODUCTION warning, stats and sample events", async () => {
    show("admin", job({}, true));
    expect(await screen.findByText("PRODUCTION replay")).toBeInTheDocument();
    expect(screen.getByText("2.0 KiB")).toBeInTheDocument();
    expect(screen.getByText("v10")).toBeInTheDocument();
    expect(screen.getAllByText("payments-prod").length).toBeGreaterThan(0);
    expect(screen.getByText(/at least once/i)).toBeInTheDocument();
    expect(screen.getByText("streamcore-replay-id")).toBeInTheDocument();
  });

  it("tells the approver that a model proposed it, and only then", async () => {
    show("operator", job({ proposedByModel: true, proposalReportId: "r-1" }));
    expect(await screen.findByRole("note")).toHaveTextContent("Proposed by the model (unverified)");
    expect(screen.getByRole("link", { name: "See the diagnosis" })).toHaveAttribute("href", "/w/local/clusters/c-sandbox/diagnostics/r-1");
  });

  it("says nothing about a model for any other replay", async () => {
    show("operator", job());
    await screen.findByRole("heading", { name: "Replay" });
    expect(screen.queryByText(/Proposed by the model/)).not.toBeInTheDocument();
  });

  it("has no production warning for a sandbox plan", async () => {
    show("admin", job());
    await screen.findByText("Sample records", { exact: false });
    expect(screen.queryByText("PRODUCTION replay")).toBeNull();
  });

  it("production approve stays disabled until the exact, case-sensitive topic is typed, then sends confirmTopic", async () => {
    const j = job({}, true);
    const f = show("admin", j, { [`POST ${W}/replays/${j.id}/approve`]: json({ ...j, status: "approved" }) });
    const approve = await screen.findByRole("button", { name: "Approve production replay" });
    expect(approve).toBeDisabled();
    const input = screen.getByLabelText("Target topic name");
    await userEvent.type(input, "Orders");
    expect(approve).toBeDisabled();
    await userEvent.clear(input);
    await userEvent.type(input, "orders ");
    expect(approve).toBeDisabled();
    await userEvent.clear(input);
    await userEvent.type(input, "orders");
    expect(approve).toBeEnabled();
    await userEvent.click(approve);
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(calls(f, "POST")[0]!.init)).toEqual({ confirmTopic: "orders" });
    expect(await screen.findByText("approved")).toBeInTheDocument();
  });

  it("an operator sees production approve disabled, with the reason", async () => {
    show("operator", job({}, true));
    const approve = await screen.findByRole("button", { name: "Approve production replay" });
    expect(approve).toBeDisabled();
    expect(screen.getByLabelText("Target topic name")).toBeDisabled();
    expect(screen.getByText(/Only workspace admins can approve a production replay/)).toBeInTheDocument();
  });

  it("a sandbox replay is approved after a simple confirm, with no body", async () => {
    const j = job();
    const f = show("operator", j, { [`POST ${W}/replays/${j.id}/approve`]: json({ ...j, status: "approved" }) });
    await userEvent.click(await screen.findByRole("button", { name: "Approve…" }));
    const dlg = await screen.findByRole("dialog");
    expect(calls(f, "POST")).toHaveLength(0);
    await userEvent.click(within(dlg).getByRole("button", { name: "Approve" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(calls(f, "POST")[0]!.init.body).toBeUndefined();
  });

  it("viewers see no action buttons; the server stays authoritative on 403", async () => {
    show("viewer", job());
    await screen.findByText("Sample records", { exact: false });
    expect(screen.queryByRole("button", { name: /Approve|Reject/ })).toBeNull();
  });

  it("shows a 403 from approve inside the confirm dialog", async () => {
    const j = job();
    show("operator", j, { [`POST ${W}/replays/${j.id}/approve`]: problem(403, "Forbidden", { detail: "Production replays need an admin." }) });
    await userEvent.click(await screen.findByRole("button", { name: "Approve…" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.click(within(dlg).getByRole("button", { name: "Approve" }));
    expect(await within(dlg).findByText("Production replays need an admin.")).toBeInTheDocument();
  });

  it("shows progress for a running job, polls every 2 s, and stops at a terminal status", async () => {
    const j = job({ status: "running", recordsDone: 4, lastSourceOffset: 13 });
    let n = 0;
    const f = show("operator", j, {
      [`GET ${W}/replays/${j.id}`]: () => json(n++ === 0 ? j : { ...j, status: "succeeded", recordsDone: 10 }),
    });
    const bar = await screen.findByRole("progressbar", { name: "Replay progress" });
    expect(bar).toHaveAttribute("aria-valuenow", "4");
    expect(bar).toHaveAttribute("aria-valuemax", "10");
    expect(screen.getByRole("button", { name: "Cancel this replay" })).toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole("progressbar")).toHaveAttribute("aria-valuenow", "10"), { timeout: 5000 });
    expect(await screen.findByText("succeeded")).toBeInTheDocument();
    const gets = () => calls(f, "GET").filter((c) => c.url.pathname === `${W}/replays/${j.id}`).length;
    const settled = gets();
    await new Promise((r) => setTimeout(r, 2600));
    expect(gets()).toBe(settled);
    expect(screen.queryByRole("button", { name: "Cancel this replay" })).toBeNull();
  }, 15000);

  it("renders hostile sample events and error text as text", async () => {
    const evil = '<img src=x onerror="window.__xss=1">';
    const j = job({ status: "failed", error: evil, plan: { ...job().plan, samples: [event(10, { value: pl(evil), dlq: { exceptionMessage: evil, exceptionClass: evil, originalTopic: null, originalPartition: null, originalOffset: null } })] } });
    show("viewer", j);
    expect((await screen.findAllByText(evil)).length).toBeGreaterThan(1);
    await userEvent.click(screen.getByRole("button", { name: "Open event at offset 10" }));
    await screen.findByRole("dialog");
    expect(document.body.querySelector("img")).toBeNull();
    expect((window as unknown as Record<string, unknown>).__xss).toBeUndefined();
  });
});

describe("replays page", () => {
  it("lists jobs and filters by status", async () => {
    const done = job({ id: "22222222-0000-0000-0000-000000000002", status: "succeeded", recordsDone: 10, approvedBy: { ...user, displayName: "Bob Admin" } });
    const f = mockApi({
      [`GET ${W}/clusters`]: clusters,
      [`GET ${W}/replays`]: (u) => json({ items: u.searchParams.get("status") === "succeeded" ? [done] : [job(), done], nextCursor: null }),
    });
    renderAs("viewer", <ReplaysPage />, "/w/local/replays", "/w/:ws/replays");
    expect(await screen.findAllByRole("link", { name: /Open replay/ })).toHaveLength(2);
    expect(screen.getByText("10 / 10")).toBeInTheDocument();
    expect(screen.getByText("Bob Admin")).toBeInTheDocument();
    await userEvent.selectOptions(screen.getByLabelText("Filter by status"), "succeeded");
    await waitFor(() => expect(screen.getAllByRole("link", { name: /Open replay/ })).toHaveLength(1));
    expect(calls(f, "GET").some((c) => c.url.searchParams.get("status") === "succeeded")).toBe(true);
  });
});
