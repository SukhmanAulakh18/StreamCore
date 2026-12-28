import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { ApiError, retryQuery } from "@/api/client";
import { SsoSection } from "@/components/SsoSection";
import { DlqLatest } from "@/components/DlqLatest";
import { LabPage } from "@/pages/LabPage";
import { isLocalhost } from "@/lib/clusters";
import { calls, json, me, mockApi, problem, renderApp, renderAs, ws } from "./helpers";
import { event, sandbox } from "./fixtures";

const W = "/api/v1/workspaces/local";
const settings = { requireSecondApprover: false, payloadMinRole: "operator", requireSso: false, requireMfa: false, modelProposals: false, warning: null };
const page = (items: unknown[] = []) => json({ items, nextCursor: null });
const none = { "GET /api/v1/auth/providers": page() };
const settingsMocks = {
  ...none,
  "GET /api/v1/me": json(me("owner")),
  [`GET ${W}/settings`]: json(settings),
  [`GET ${W}/webhooks`]: json({ items: [], nextCursor: null, hostsAllowed: false }),
  [`GET ${W}/scim/tokens`]: page(),
  [`GET ${W}/scim/group-roles`]: page(),
};
const refusal = (slug: string) =>
  problem(403, slug === "mfa-required" ? "Second factor required" : "Single sign-on required", { type: `https://streamcore.dev/problems/${slug}`, detail: "This workspace requires more." });

describe("settings page", () => {
  it("holds guardrails and webhooks, is in the nav, and says when no webhook host is allowed", async () => {
    mockApi(settingsMocks);
    renderApp("/w/local/settings");
    await screen.findByRole("region", { name: "Guardrails" });
    expect(screen.getByRole("link", { name: "Settings" })).toHaveAttribute("href", "/w/local/settings");
    expect(await screen.findByText(/No webhook hosts are allowed on this installation/)).toHaveTextContent("STREAMCORE_WEBHOOK_ALLOWED_HOSTS");
  });

  it("redirects the section paths to it", async () => {
    mockApi(settingsMocks);
    renderApp("/w/local/webhooks");
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/w/local/settings"));
  });

  it("lets an owner rename the workspace", async () => {
    const f = mockApi({ ...settingsMocks, [`PATCH ${W}`]: json(ws("local", "Payments")) });
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Workspace name" });
    const input = within(section).getByLabelText("Name");
    await userEvent.clear(input);
    await userEvent.type(input, "Payments");
    await userEvent.click(within(section).getByRole("button", { name: "Rename workspace" }));
    await within(section).findByText("Name saved.");
    expect(JSON.parse(calls(f, "PATCH")[0]!.init.body as string)).toEqual({ name: "Payments" });
  });

  it("does not offer the rename to an admin", async () => {
    mockApi({ ...settingsMocks, "GET /api/v1/me": json(me("admin")) });
    renderApp("/w/local/settings");
    await screen.findByRole("region", { name: "Guardrails" });
    expect(screen.queryByRole("region", { name: "Workspace name" })).not.toBeInTheDocument();
  });

  it("shows a webhook error for a field the form has no input for", async () => {
    mockApi({
      ...settingsMocks,
      [`POST ${W}/webhooks`]: problem(422, "Host not allowed", {
        type: "https://streamcore.dev/problems/host-not-allowed",
        detail: "Host 'x' is not on the webhook allowlist.",
        errors: [{ field: "bootstrapServers", message: "Host 'x' is not on the webhook allowlist." }],
      }),
    });
    renderApp("/w/local/settings");
    await userEvent.click(await screen.findByRole("button", { name: "Add webhook" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText("Name"), "ops");
    await userEvent.type(within(dialog).getByLabelText("URL"), "https://x/hook");
    await userEvent.click(within(dialog).getAllByRole("checkbox")[0]!);
    await userEvent.click(within(dialog).getByRole("button", { name: "Create webhook" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Host not allowed: Host 'x' is not on the webhook allowlist.");
  });
});

describe("sign-in refusals", () => {
  it("shows only the reason and a way to the Account page, not the role hint", async () => {
    mockApi({ ...none, "GET /api/v1/me": json(me("viewer")), [`GET ${W}/clusters`]: refusal("mfa-required") });
    renderApp("/w/local");
    expect(await screen.findByRole("link", { name: "Go to your Account page" })).toHaveAttribute("href", "/account");
    expect(screen.queryByText(/Your role in this workspace/)).not.toBeInTheDocument();
  });

  it("offers the provider for single sign-on", async () => {
    mockApi({ "GET /api/v1/auth/providers": page([{ id: "okta", displayName: "Okta" }]), "GET /api/v1/me": json(me("viewer")), [`GET ${W}/clusters`]: refusal("sso-required") });
    renderApp("/w/local");
    expect(await screen.findByRole("link", { name: "Sign in with Okta" })).toBeInTheDocument();
  });

  it("does not put an error block on the Account page", async () => {
    mockApi({ ...none, "GET /api/v1/me": json(me("viewer")), "GET /api/v1/auth/identities": json({ items: [], hasPassword: true }), "GET /api/v1/auth/totp": json({ enabled: false, recoveryCodesLeft: 0 }), [`GET ${W}/tokens`]: refusal("mfa-required") });
    renderApp("/account");
    expect(await screen.findByText(/Tokens for this workspace are not available/)).toBeInTheDocument();
    expect(screen.queryByText("Second factor required")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Create token" })).not.toBeInTheDocument();
  });
});

describe("closed registration", () => {
  const closed = { ...none, "GET /api/v1/auth/setup": json({ setupTokenRequired: false, registrationOpen: false }) };

  it("offers no account creation on the sign-in page", async () => {
    const f = mockApi(closed);
    renderApp("/login");
    await screen.findByRole("button", { name: "Sign in" });
    await waitFor(() => expect(screen.queryByRole("link", { name: "Create one" })).not.toBeInTheDocument());
    expect(calls(f).some((c) => c.url.pathname === "/api/v1/auth/setup")).toBe(true);
  });

  it("keeps the way to an invite", async () => {
    mockApi(closed);
    renderApp("/login?next=%2Finvite%2Fabc");
    await waitFor(() => expect(screen.getByRole("link", { name: "Create one" })).toHaveAttribute("href", "/register?invite=abc"));
  });

  it("shows no form on /register without an invite, and the form with one", async () => {
    mockApi(closed);
    const first = renderApp("/register");
    expect(await screen.findByText(/Registration is closed; ask for an invite/)).toBeInTheDocument();
    expect(screen.queryByLabelText("Password")).not.toBeInTheDocument();
    first.unmount();
    renderApp("/register?invite=abc");
    expect(await screen.findByLabelText("Password")).toBeInTheDocument();
  });
});

describe("unreachable cluster", () => {
  const cluster = { ...sandbox, id: "c1", name: "local", bootstrapServers: "localhost:9092" };

  it("names the address, hints about localhost and tucks the technical detail away", async () => {
    mockApi({
      "GET /api/v1/me": json(me("viewer")),
      [`GET ${W}/clusters/c1`]: json(cluster),
      [`GET ${W}/clusters/c1/topics`]: problem(502, "Kafka unavailable", { type: "https://streamcore.dev/problems/kafka-unavailable", detail: "TimeoutException: Call: listTopics" }),
    });
    renderApp("/w/local/clusters/c1/topics");
    expect(await screen.findByText(/could not reach the cluster at localhost:9092/)).toBeInTheDocument();
    expect(screen.getByText(/kafka:9092/)).toBeInTheDocument();
    expect(screen.getByText("TimeoutException: Call: listTopics").closest("details")).not.toHaveAttribute("open");
  });

  it("does not retry an unreachable cluster or a 4xx, but retries other failures", () => {
    const err = (status: number, type?: string) => new ApiError({ status, title: "x", ...(type ? { type } : {}) });
    expect(retryQuery(0, err(502, "https://streamcore.dev/problems/kafka-unavailable"))).toBe(false);
    expect(retryQuery(0, err(404))).toBe(false);
    expect(retryQuery(0, err(503))).toBe(true);
    expect(retryQuery(2, err(503))).toBe(false);
  });

  it("recognises this machine's addresses only", () => {
    for (const s of ["localhost:9092", "127.0.0.1:9092", "[::1]:9092", "kafka:9092,localhost:1"]) expect(isLocalhost(s)).toBe(true);
    for (const s of ["kafka:9092", "localhost.example.com:9092", "10.127.0.0:1"]) expect(isLocalhost(s)).toBe(false);
  });

  it("sends /w/:ws/clusters to the list", async () => {
    mockApi({ "GET /api/v1/me": json(me("viewer")), [`GET ${W}/clusters`]: page() });
    renderApp("/w/local/clusters");
    await screen.findByText("No clusters registered yet");
    expect(screen.getByTestId("location").textContent).toBe("/w/local");
  });
});

describe("dead letter queue", () => {
  it("lists the newest failures of all partitions with why they failed", async () => {
    const part = (partition: number, endOffset: number) => ({ partition, leader: 1, replicas: [1], inSyncReplicas: [1], startOffset: 0, endOffset });
    const failed = (partition: number, message: string, at: string) =>
      event(0, { partition, timestamp: at, dlq: { exceptionMessage: message, exceptionClass: "a.b.BadAmount", originalTopic: "orders", originalPartition: 0, originalOffset: 1 } });
    const f = mockApi({
      [`GET ${W}/clusters/c/topics/orders.dlq/events`]: (url) => {
        const p = Number(url.searchParams.get("partition"));
        return page([failed(p, `boom ${p}`, `2026-12-0${p + 1}T10:00:00Z`)]);
      },
    });
    renderAs("viewer", <DlqLatest ws="local" clusterId="c" topic="orders.dlq" partitions={[part(0, 1), part(1, 1), part(2, 0)]} />, "/", "/");
    const rows = await screen.findAllByText(/boom \d/);
    expect(rows.map((r) => r.textContent)).toEqual(["boom 1", "boom 0"]);
    expect(screen.getAllByText("BadAmount")).toHaveLength(2);
    expect(calls(f).map((c) => c.url.searchParams.get("fromEnd"))).toEqual(["20", "20"]); // the empty partition is not read
  });
});

describe("unavailable features say so", () => {
  it("disables an experiment whose dependency is not running, with the reason", async () => {
    const exp = { id: "dependency_failure", name: "Dependency failure", description: "d", invariants: [], catches: [], defaults: {}, limits: {} };
    mockApi({ [`GET ${W}/lab/experiments`]: json({ items: [exp], sampleBugs: [], unavailable: { dependency_failure: "Start it with 'docker compose --profile lab up -d toxiproxy'." } }) });
    renderAs("operator", <LabPage />, "/w/local/lab", "/w/:ws/lab");
    expect(await screen.findByRole("button", { name: "Run Dependency failure" })).toBeDisabled();
    expect(screen.getByText(/--profile lab up -d toxiproxy/)).toBeInTheDocument();
  });

  it("says single sign-on is not configured", async () => {
    mockApi({ ...none, "GET /api/v1/auth/identities": json({ items: [], hasPassword: true }) });
    renderAs("viewer", <SsoSection />, "/account", "/account");
    expect(await screen.findByText(/Single sign-on is not configured on this installation/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "How an operator sets it up" })).toHaveAttribute("href", expect.stringContaining("docs/auth/sso.md"));
  });
});
