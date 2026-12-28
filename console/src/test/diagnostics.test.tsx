import { screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DiagnosticFinding, DiagnosticModelSection, DiagnosticReport, DiagnosticReportSummary } from "@/api/types";
import { DiagnosticReportPage } from "@/pages/DiagnosticReportPage";
import { DiagnosticsPage } from "@/pages/DiagnosticsPage";
import { calls, json, mockApi, problem, renderAs, renderRoute } from "./helpers";

afterEach(() => vi.unstubAllGlobals());

const BASE = "/api/v1/workspaces/local/clusters/c/diagnostics";
const LIST = "/w/:ws/clusters/:clusterId/diagnostics";
const DETAIL = `${LIST}/:reportId`;

const summary = (over: Partial<DiagnosticReportSummary> = {}): DiagnosticReportSummary => ({
  id: "r-1", clusterId: "c", status: "DONE", startedAt: "2026-12-22T10:00:00Z", finishedAt: "2026-12-22T10:00:16Z",
  startedBy: "ada@example.com", counts: { critical: 0, warning: 0, info: 0 }, error: null, ...over,
});

const finding = (ruleId: string, severity: DiagnosticFinding["severity"], over: Partial<DiagnosticFinding> = {}): DiagnosticFinding => ({
  ruleId, severity, title: `Title of ${ruleId}`, explanation: "Why.", nextChecks: ["Look at it."], runbook: null,
  evidence: [{ kind: "topic", topic: "orders", partition: null, group: null, metric: "size", value: "5", threshold: "above 0" }],
  ...over,
});

const modelSection = (over: Partial<DiagnosticModelSection> = {}): DiagnosticModelSection => ({
  used: false, reason: "no model configured", status: "SKIPPED", provider: null, model: null, requestedModel: null,
  effort: null, turns: null, toolCalls: null, inputTokens: null, outputTokens: null, cacheCreationInputTokens: null,
  cacheReadInputTokens: null, stopReason: null, latencyMs: null, estimatedCostUsd: null, hypotheses: [], summary: null,
  droppedEvidence: null, runbook: null, error: null, ...over,
});

const answered = (over: Partial<DiagnosticModelSection> = {}) =>
  modelSection({
    used: true, reason: null, status: "OK", provider: "anthropic", model: "claude-opus-5-6", effort: "medium", turns: 2, toolCalls: 3,
    cacheCreationInputTokens: 2000, cacheReadInputTokens: 3000, latencyMs: 4210, estimatedCostUsd: 0.0246,
    inputTokens: 1200, outputTokens: 80, stopReason: "end_turn", summary: "Billing stopped.", droppedEvidence: 1,
    hypotheses: [
      {
        cause: "Consumer stopped", category: "stuck-consumer", confidence: "high", explanation: "No commits.", droppedEvidence: 0, unsupported: false,
        evidence: [{ kind: "group-partition", topic: "orders", partition: 1, group: "billing" }],
      },
      { cause: "Broker trouble", confidence: "low", explanation: "A guess.", droppedEvidence: 1, unsupported: true, evidence: [] },
    ],
    ...over,
  });

const report = (findings: DiagnosticFinding[], over: Partial<DiagnosticReport> = {}, capped = false): DiagnosticReport => ({
  id: "r-1", workspaceId: "w", clusterId: "c", status: "DONE", startedAt: "2026-12-22T10:00:00Z", finishedAt: "2026-12-22T10:00:16Z",
  startedBy: "ada@example.com", findings, model: modelSection(), error: null,
  snapshot: {
    firstAt: "2026-12-22T10:00:00Z", secondAt: "2026-12-22T10:00:15Z", windowMillis: 15000, topics: [{}, {}], groups: [{}],
    limits: { maxTopics: 500, maxGroups: 200, topicsCapped: capped, groupsCapped: false },
  },
  ...over,
});

const list = (...items: DiagnosticReportSummary[]) => json({ items, nextCursor: null });
const showReport = (body: DiagnosticReport) => {
  mockApi({ [`GET ${BASE}/r-1`]: json(body) });
  renderRoute(<DiagnosticReportPage />, "/w/local/clusters/c/diagnostics/r-1", DETAIL);
};

describe("diagnostic report", () => {
  it("groups findings by severity, most severe first, whatever order they arrive in", async () => {
    showReport(report([finding("note", "INFO"), finding("lag", "WARNING"), finding("offline", "CRITICAL"), finding("skew", "WARNING")]));
    await screen.findByRole("region", { name: "Critical findings" });
    expect(screen.getAllByRole("region").map((r) => r.getAttribute("aria-label")).filter(Boolean)).toEqual(["Critical findings", "Warning findings", "Info findings"]);
    expect(screen.getAllByRole("heading", { level: 4 }).map((h) => h.textContent)).toEqual(["Title of offline", "Title of lag", "Title of skew", "Title of note"]);
  });

  it("links evidence to topics and groups, and renders names as text", async () => {
    const evil = "<img src=x onerror=alert(1)>";
    showReport(
      report([
        finding("stuck", "CRITICAL", {
          evidence: [{ kind: "group-partition", topic: "orders", partition: 2, group: evil, metric: "lag", value: "9", threshold: null }],
        }),
      ]),
    );
    const table = await screen.findByRole("table", { name: "Evidence for Title of stuck" });
    expect(within(table).getByRole("link", { name: "orders" })).toHaveAttribute("href", "/w/local/clusters/c/topics/orders");
    expect(within(table).getByRole("link", { name: evil })).toHaveAttribute("href", `/w/local/clusters/c/groups/${encodeURIComponent(evil)}`);
    expect(document.querySelector("img")).toBeNull();
    expect(screen.getByText("No model used: no model configured")).toBeInTheDocument();
    expect(screen.queryByText(/snapshot was capped/)).not.toBeInTheDocument();
  });

  it("labels a model answer as unverified, after the findings, with evidence links and stats", async () => {
    showReport(report([finding("lag", "WARNING")], { model: answered() }));
    const panel = await screen.findByRole("region", { name: "Model" });
    expect(within(panel).getByText("Model-generated, unverified")).toBeInTheDocument();
    expect(within(panel).getByText("claude-opus-5-6")).toBeInTheDocument();
    expect(within(panel).getByText("Billing stopped.")).toBeInTheDocument();
    expect(within(panel).getByText("high confidence")).toBeInTheDocument();
    expect(within(panel).getByText("stuck-consumer")).toBeInTheDocument();
    expect(within(panel).getByRole("link", { name: "billing" })).toHaveAttribute("href", "/w/local/clusters/c/groups/billing");
    expect(within(panel).getByRole("link", { name: "orders" })).toHaveAttribute("href", "/w/local/clusters/c/topics/orders");
    expect(within(panel).getByText("unsupported: no valid evidence")).toBeInTheDocument();
    expect(within(panel).getByText(/1 cited reference\(s\) not in the snapshot were dropped/)).toBeInTheDocument();
    expect(within(panel).getByText(/2 turns · 3 tool calls · 1,200 input tokens · 80 output tokens/)).toBeInTheDocument();
    const headings = screen.getAllByRole("heading").map((h) => h.textContent);
    expect(headings.indexOf("Model")).toBeGreaterThan(headings.indexOf("Title of lag"));
  });

  it("shows what the answer used: model, tokens, cache, latency and estimated cost", async () => {
    showReport(report([], { model: answered() }));
    const usage = await screen.findByLabelText("Model usage");
    expect(usage).toHaveTextContent("claude-opus-5-6");
    expect(usage).toHaveTextContent("1,200 input tokens");
    expect(usage).toHaveTextContent("3,000 read from cache");
    expect(usage).toHaveTextContent("2,000 written to cache");
    expect(usage).toHaveTextContent("80 output tokens");
    expect(usage).toHaveTextContent("4.2 s");
    expect(usage).toHaveTextContent("~$0.0246");
  });

  it("says the cost is unknown for a model without a price, and shows the usage of a failed run", async () => {
    showReport(report([], { model: answered({ used: false, status: "FAILED", reason: "model request failed (turn limit reached)", estimatedCostUsd: null }) }));
    expect(await screen.findByLabelText("Model usage")).toHaveTextContent("cost unknown");
  });

  it("shows model text as plain text, never as markup or markdown", async () => {
    const evil = '<img src=x onerror=alert(1)> **bold** [x](javascript:alert(1))';
    const hypotheses = [{ cause: evil, confidence: "low" as const, explanation: evil, droppedEvidence: 0, unsupported: true, evidence: [] }];
    showReport(report([], { model: answered({ summary: evil, hypotheses }) }));
    const panel = await screen.findByRole("region", { name: "Model" });
    expect(within(panel).getAllByText(evil)).toHaveLength(3);
    expect(panel.querySelector("img, a, strong")).toBeNull();
  });

  it.each(["FAILED", "REFUSED"] as const)("shows only a muted message when the model %s", async (status) => {
    const reason = status === "FAILED" ? "model request failed (rate limited)" : "the model declined to answer";
    showReport(report([finding("lag", "WARNING")], { model: modelSection({ status, reason, error: reason, provider: "anthropic" }) }));
    expect(await screen.findByText(`No model used: ${reason}`)).toHaveClass("text-muted");
    expect(screen.queryByText("Model-generated, unverified")).not.toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Title of lag" })).toBeInTheDocument();
  });

  it("links the runbook section of a finding and of the model's answer, and only where there is one", async () => {
    const docs = "https://github.com/SukhmanAulakh18/StreamCore/blob/main/docs/runbooks/kafka-incidents.md";
    showReport(
      report([finding("lag", "WARNING", { runbook: "consumer-lag-growing" }), finding("old", "INFO")], {
        model: answered({ runbook: "stuck-consumer" }),
      }),
    );
    await screen.findByRole("region", { name: "Model" });
    expect(screen.getAllByRole("link", { name: "Runbook" }).map((a) => a.getAttribute("href"))).toEqual([
      `${docs}#consumer-lag-growing`,
      `${docs}#stuck-consumer`,
    ]);
  });

  it("says which finding likely caused another, and nothing where none does", async () => {
    showReport(
      report([
        finding("rebalancing", "WARNING"),
        finding("lag", "WARNING", { explainedBy: { ruleId: "rebalancing", title: "Group <b>billing</b> is rebalancing" } }),
        finding("skew", "WARNING", { explainedBy: null }),
      ]),
    );
    const line = await screen.findByText(/Likely caused by/);
    expect(line).toHaveTextContent("Likely caused by Group <b>billing</b> is rebalancing");
    expect(line.closest("article")).toHaveTextContent("Title of lag");
    expect(screen.getAllByText(/Likely caused by/)).toHaveLength(1);
  });

  it("says that no rule matched, not that the cluster is healthy", async () => {
    showReport(report([]));
    expect(await screen.findByText("No rule matched")).toBeInTheDocument();
    expect(screen.getByText(/does not mean the cluster or the application is healthy/)).toBeInTheDocument();
    expect(screen.getByText("15 s")).toBeInTheDocument();
  });

  it("notes a capped snapshot", async () => {
    showReport(report([], {}, true));
    expect(await screen.findByRole("note")).toHaveTextContent("The snapshot was capped. Only the first 500 topics by name were read.");
  });

  it("shows the stored error of a failed report", async () => {
    showReport(report([], { status: "FAILED", snapshot: null, error: "Could not connect to the cluster." }));
    expect(await screen.findByRole("alert")).toHaveTextContent("Could not connect to the cluster.");
    expect(screen.queryByText("No rule matched")).not.toBeInTheDocument();
  });
});

describe("diagnostics list", () => {
  const page = "/w/local/clusters/c/diagnostics";

  it("disables Run diagnosis for a viewer and says why", async () => {
    mockApi({ [`GET ${BASE}`]: list() });
    renderAs("viewer", <DiagnosticsPage />, page, LIST);
    expect(await screen.findByText("No diagnoses yet")).toBeInTheDocument();
    const button = screen.getByRole("button", { name: "Run diagnosis" });
    expect(button).toBeDisabled();
    expect(button).toHaveAccessibleDescription(/operator role or above/);
  });

  it("starts a diagnosis as an operator", async () => {
    const f = mockApi({ [`GET ${BASE}`]: list(), [`POST ${BASE}`]: json(summary({ status: "RUNNING" }), 202) });
    renderAs("operator", <DiagnosticsPage />, page, LIST);
    await userEvent.click(await screen.findByRole("button", { name: "Run diagnosis" }));
    expect(calls(f, "POST")).toHaveLength(1);
  });

  it("shows the server's message when one is already running (409)", async () => {
    mockApi({ [`GET ${BASE}`]: list(), [`POST ${BASE}`]: problem(409, "Conflict", { detail: "A diagnostic report is already running for this cluster." }) });
    renderAs("operator", <DiagnosticsPage />, page, LIST);
    await userEvent.click(await screen.findByRole("button", { name: "Run diagnosis" }));
    expect(await screen.findByRole("alert")).toHaveTextContent("A diagnostic report is already running for this cluster.");
  });

  it("polls while a report is running and stops once it finishes", async () => {
    let gets = 0;
    mockApi({
      [`GET ${BASE}`]: () => list(summary(++gets === 1 ? { status: "RUNNING" } : { counts: { critical: 1, warning: 2, info: 0 } })),
    });
    renderAs("viewer", <DiagnosticsPage />, page, LIST);
    expect(await screen.findByText("RUNNING")).toBeInTheDocument();
    expect(await screen.findByText("DONE", {}, { timeout: 4000 })).toBeInTheDocument();
    expect(screen.getByText("critical", { exact: false })).toHaveTextContent("1 critical");
    await new Promise((r) => setTimeout(r, 2000));
    expect(gets).toBe(2);
  }, 10_000);
});

describe("proposed action", () => {
  const proposal = {
    kind: "replay" as const, sourceTopic: "orders.dlq", targetTopic: "orders", sourcePartition: 0, fromOffset: 0, toOffset: 5,
    reason: "The failures have stopped.", status: "open" as const, replayId: null,
  };
  const WS = "/api/v1/workspaces/local/diagnostics/reports/r-1/proposal";
  const body = report([], { model: answered({ proposal }) });
  const open = (role: "viewer" | "operator", extra: Record<string, Response> = {}) => {
    const f = mockApi({ [`GET ${BASE}/r-1`]: json(body), ...extra });
    renderAs(role, <DiagnosticReportPage />, "/w/local/clusters/c/diagnostics/r-1", DETAIL);
    return f;
  };

  it("is labelled unverified and plans through the server", async () => {
    const f = open("operator", { [`POST ${WS}/plan`]: json({ id: "j-1" }, 201) });
    const card = await screen.findByRole("region", { name: "Proposed action" });
    expect(within(card).getByText("Proposed by the model (unverified)")).toBeInTheDocument();
    expect(card).toHaveTextContent("orders.dlq (partition 0, offsets 0 to 5) into orders");
    await userEvent.click(within(card).getByRole("button", { name: "Plan this replay" }));
    expect(calls(f, "POST").map((c) => c.url.pathname)).toEqual([`${WS}/plan`]);
  });

  it("can be dismissed, and shows why the server refused", async () => {
    const f = open("operator", { [`POST ${WS}/dismiss`]: problem(409, "Conflict", { detail: "The proposal was already planned or dismissed." }) });
    const card = await screen.findByRole("region", { name: "Proposed action" });
    await userEvent.click(within(card).getByRole("button", { name: "Dismiss" }));
    expect(await within(card).findByRole("alert")).toHaveTextContent("already planned or dismissed");
    expect(calls(f, "POST").map((c) => c.url.pathname)).toEqual([`${WS}/dismiss`]);
  });

  it("offers a viewer no action", async () => {
    open("viewer");
    const card = await screen.findByRole("region", { name: "Proposed action" });
    expect(within(card).queryByRole("button")).not.toBeInTheDocument();
  });
});
