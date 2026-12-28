import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { ExperimentCatalogue, LabRun } from "@/api/types";
import { LabPage } from "@/pages/LabPage";
import { LabRunPage } from "@/pages/LabRunPage";
import { LabRunsPage } from "@/pages/LabRunsPage";
import { prod, sandbox, user } from "./fixtures";
import { calls, json, mockApi, problem, renderAs } from "./helpers";

afterEach(() => {
  vi.unstubAllGlobals();
  delete (window as unknown as Record<string, unknown>).__xss;
});

const W = "/api/v1/workspaces/local";
const body = (init: RequestInit) => JSON.parse(String(init.body)) as Record<string, unknown>;

const catalogue: ExperimentCatalogue = {
  items: [
    {
      id: "duplicate", name: "Duplicate delivery", description: "Delivers some records twice.",
      invariants: ["no_loss", "no_duplicates"], catches: ["not_idempotent"],
      defaults: { records: 1000, duplicateRate: 10 }, limits: { records: 5000, duplicateRate: 50 },
    },
    { id: "burst", name: "Traffic burst", description: "Sudden spike.", invariants: ["bounded_memory"], catches: ["unbounded_buffer"], defaults: {}, limits: {} },
  ],
  unavailable: {},
  sampleBugs: [
    { id: "not_idempotent", description: "Handler is not idempotent." },
    { id: "unbounded_buffer", description: "Buffers without bound." },
  ],
};

const run = (extra: Partial<LabRun> = {}): LabRun => ({
  id: "33333333-0000-0000-0000-000000000003", experiment: "duplicate", clusterId: "c-sandbox", sampleBugs: ["not_idempotent"],
  status: "running", startedBy: user, startedAt: "2026-12-01T10:00:00Z", finishedAt: null, report: null, ...extra,
});

describe("lab catalogue and run dialog", () => {
  const show = (role: "viewer" | "operator", clusters = [prod, sandbox], extra: Record<string, Response | ((u: URL, i: RequestInit) => Response)> = {}) => {
    const f = mockApi({
      [`GET ${W}/lab/experiments`]: json(catalogue),
      [`GET ${W}/clusters`]: json({ items: clusters, nextCursor: null }),
      ...extra,
    });
    renderAs(role, <LabPage />, "/w/local/lab", "/w/:ws/lab");
    return f;
  };

  it("shows catalogue cards with invariants and the bugs each experiment catches", async () => {
    show("viewer");
    const card = (await screen.findByRole("heading", { name: "Duplicate delivery" })).closest("li")!;
    expect(within(card).getByText("no_duplicates")).toBeInTheDocument();
    expect(within(card).getByText("not_idempotent")).toBeInTheDocument();
    expect(within(card).getByText("Delivers some records twice.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Run/ })).toBeNull();
  });

  it("lists only sandbox clusters, preselects the caught bugs, and sends config overrides and sampleBugs", async () => {
    const f = show("operator", [prod, sandbox], { [`POST ${W}/lab/runs`]: json(run(), 202) });
    await userEvent.click(await screen.findByRole("button", { name: "Run Duplicate delivery" }));
    const dlg = await screen.findByRole("dialog");
    await waitFor(() => expect(within(dlg).getAllByRole("option")).toHaveLength(1));
    expect(within(dlg).getByRole("option")).toHaveTextContent("demo");
    expect(within(dlg).queryByText("payments-prod")).toBeNull();
    expect(within(dlg).getByRole("checkbox", { name: /^not_idempotent/ })).toBeChecked();
    expect(within(dlg).getByRole("checkbox", { name: /^unbounded_buffer/ })).not.toBeChecked();
    expect(within(dlg).getByText(/Turn bugs off to see a passing run/)).toBeInTheDocument();
    const records = within(dlg).getByLabelText("records");
    expect(records).toHaveAttribute("max", "5000");
    await userEvent.clear(records);
    await userEvent.type(records, "2000");
    await userEvent.click(within(dlg).getByRole("checkbox", { name: /^unbounded_buffer/ }));
    await userEvent.click(within(dlg).getByRole("button", { name: "Start run" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(calls(f, "POST")[0]!.init)).toEqual({
      experiment: "duplicate", clusterId: "c-sandbox", config: { records: 2000 }, sampleBugs: ["not_idempotent", "unbounded_buffer"],
    });
  });

  it("turning every bug off sends an empty sampleBugs list and no config", async () => {
    const f = show("operator", [sandbox], { [`POST ${W}/lab/runs`]: json(run({ sampleBugs: [] }), 202) });
    await userEvent.click(await screen.findByRole("button", { name: "Run Duplicate delivery" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.click(await within(dlg).findByRole("checkbox", { name: /^not_idempotent/ }));
    await userEvent.click(within(dlg).getByRole("button", { name: "Start run" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(calls(f, "POST")[0]!.init)).toEqual({ experiment: "duplicate", clusterId: "c-sandbox", sampleBugs: [] });
  });

  it("blocks values over a limit", async () => {
    show("operator", [sandbox]);
    await userEvent.click(await screen.findByRole("button", { name: "Run Duplicate delivery" }));
    const dlg = await screen.findByRole("dialog");
    const rate = await within(dlg).findByLabelText("duplicateRate");
    await userEvent.clear(rate);
    await userEvent.type(rate, "51");
    expect(within(dlg).getByRole("button", { name: "Start run" })).toBeDisabled();
  });

  it("explains how to mark a sandbox when there is none", async () => {
    show("operator", [prod]);
    await userEvent.click(await screen.findByRole("button", { name: "Run Duplicate delivery" }));
    const dlg = await screen.findByRole("dialog");
    expect(await within(dlg).findByText("This workspace has no sandbox cluster.")).toBeInTheDocument();
    expect(within(dlg).getByText(/mark a cluster as a sandbox/)).toBeInTheDocument();
    expect(within(dlg).queryByRole("button", { name: "Start run" })).toBeNull();
  });

  it("shows a 409 (another run active) in the dialog", async () => {
    show("operator", [sandbox], { [`POST ${W}/lab/runs`]: problem(409, "Conflict", { detail: "Another run is active in this workspace." }) });
    await userEvent.click(await screen.findByRole("button", { name: "Run Duplicate delivery" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.click(await within(dlg).findByRole("button", { name: "Start run" }));
    expect(await within(dlg).findByText(/Another run is active/)).toBeInTheDocument();
  });
});

describe("lab run page", () => {
  const evil = '<img src=x onerror="window.__xss=1">';
  const failed = run({
    status: "failed",
    finishedAt: "2026-12-01T10:05:00Z",
    report: {
      environment: { os: "Linux", kafka: "4.0" },
      config: { records: 1000 },
      baseline: { throughput: 900, p99Ms: 12 },
      fault: { throughput: 400, p99Ms: 250 },
      invariants: [
        { invariant: "no_loss", passed: true, evidence: { sent: 1000, received: 1000 } },
        { invariant: "no_duplicates", passed: false, evidence: { duplicates: 37, exampleKeys: ["k-1", evil] } },
      ],
      limitHit: "max_duration",
      cleanup: "partial",
    },
  });
  const show = (role: "viewer" | "operator", r: LabRun | ((n: number) => LabRun), extra: Record<string, Response | ((u: URL, i: RequestInit) => Response)> = {}) => {
    let n = 0;
    const f = mockApi({
      [`GET ${W}/lab/runs/${run().id}`]: () => json(typeof r === "function" ? r(n++) : r),
      [`GET ${W}/clusters`]: json({ items: [sandbox], nextCursor: null }),
      ...extra,
    });
    renderAs(role, <LabRunPage />, `/w/local/lab/runs/${run().id}`, "/w/:ws/lab/runs/:runId");
    return f;
  };

  it("says that a failure with seeded bugs on was the expected result", async () => {
    show("viewer", failed);
    expect(await screen.findByText(/Failed as expected/)).toBeInTheDocument();
  });

  it("renders a failed report: invariants with evidence, measurements, environment, limit and cleanup", async () => {
    show("viewer", failed);
    const table = (await screen.findByRole("heading", { name: /Invariants/ })).closest("section")!;
    expect(within(table).getByText("pass")).toBeInTheDocument();
    const failRow = within(table).getByText("fail").closest("tr")!;
    expect(within(failRow).getByText("no_duplicates")).toBeInTheDocument();
    expect(failRow.textContent).toContain('"duplicates": 37');
    const m = screen.getByRole("region", { name: "Baseline and fault measurements" });
    expect(within(m.querySelector("tr:nth-child(1)") as HTMLElement).getByText("Baseline (no fault)")).toBeInTheDocument();
    expect(within(m).getByText("250")).toBeInTheDocument();
    expect(screen.getByText("Linux")).toBeInTheDocument();
    expect(screen.getByText("max_duration")).toBeInTheDocument();
    expect(screen.getByText("partial")).toBeInTheDocument();
    expect(screen.getByText("failed")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Cancel this run" })).toBeNull();
  });

  it("renders evidence strings as text, never markup", async () => {
    show("viewer", failed);
    await screen.findByRole("heading", { name: /Invariants/ });
    expect(document.body.textContent).toContain("<img src=x onerror=");
    expect(document.body.querySelector("img")).toBeNull();
    expect((window as unknown as Record<string, unknown>).__xss).toBeUndefined();
  });

  it("polls while running, then shows the report and stops", async () => {
    const f = show("operator", (n) => (n === 0 ? run() : failed));
    expect(await screen.findByRole("button", { name: "Cancel this run" })).toBeInTheDocument();
    expect(screen.getByText(/Running\. This page refreshes every 2 seconds/)).toBeInTheDocument();
    expect(await screen.findByRole("heading", { name: /Invariants/ }, { timeout: 5000 })).toBeInTheDocument();
    const gets = () => calls(f, "GET").filter((c) => c.url.pathname === `${W}/lab/runs/${run().id}`).length;
    const settled = gets();
    await new Promise((r) => setTimeout(r, 2600));
    expect(gets()).toBe(settled);
    expect(screen.queryByRole("button", { name: "Cancel this run" })).toBeNull();
  }, 15000);

  it("cancels a running run", async () => {
    const f = show("operator", run(), { [`POST ${W}/lab/runs/${run().id}/cancel`]: json(run({ status: "cancelled" })) });
    await userEvent.click(await screen.findByRole("button", { name: "Cancel this run" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.click(within(dlg).getByRole("button", { name: "Cancel run" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(await screen.findByText("cancelled")).toBeInTheDocument();
  });

  it("hides Cancel from viewers", async () => {
    show("viewer", run());
    await screen.findByText(/Running\./);
    expect(screen.queryByRole("button", { name: "Cancel this run" })).toBeNull();
  });
});

describe("lab runs page", () => {
  it("lists runs with status and cluster name", async () => {
    mockApi({
      [`GET ${W}/lab/runs`]: json({ items: [run({ status: "passed" })], nextCursor: null }),
      [`GET ${W}/clusters`]: json({ items: [sandbox], nextCursor: null }),
    });
    renderAs("viewer", <LabRunsPage />, "/w/local/lab/runs", "/w/:ws/lab/runs");
    expect(await screen.findByText("passed")).toBeInTheDocument();
    expect(await screen.findByText("demo")).toBeInTheDocument();
    expect(screen.getByText("not_idempotent")).toBeInTheDocument();
  });
});
