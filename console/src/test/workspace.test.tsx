import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { calls, json, me, mockApi, problem, renderApp, user } from "./helpers";

beforeEach(() => {
  localStorage.clear();
  Object.defineProperty(navigator, "clipboard", { value: { writeText: vi.fn(() => Promise.resolve()) }, configurable: true });
});
afterEach(() => vi.unstubAllGlobals());

const empty = json({ items: [], nextCursor: null });
const loc = () => screen.getByTestId("location").textContent;
const body = (c: { init: RequestInit }) => JSON.parse(String(c.init.body)) as Record<string, unknown>;

describe("navigation", () => {
  it("hides Invites, API keys and Audit from a viewer; shows Members and the role", async () => {
    mockApi({ "GET /api/v1/me": json(me("viewer")), "GET /api/v1/workspaces/local/clusters": empty });
    renderApp("/w/local");
    const nav = await screen.findByRole("navigation", { name: "Workspace" });
    expect(within(nav).getByRole("link", { name: "Clusters" })).toBeInTheDocument();
    expect(within(nav).getByRole("link", { name: "Members" })).toBeInTheDocument();
    for (const n of ["Invites", "API keys", "Audit"]) expect(within(nav).queryByRole("link", { name: n })).toBeNull();
    for (const n of ["Replays", "Lab"]) expect(within(nav).getByRole("link", { name: n })).toBeInTheDocument();
    expect(screen.getByLabelText("Your role: viewer")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Register cluster" })).toBeNull();
  });

  it("shows every item to an admin", async () => {
    mockApi({ "GET /api/v1/me": json(me("admin")), "GET /api/v1/workspaces/local/clusters": empty });
    renderApp("/w/local");
    const nav = await screen.findByRole("navigation", { name: "Workspace" });
    for (const n of ["Clusters", "Replays", "Lab", "Members", "Invites", "API keys", "Audit"]) expect(within(nav).getByRole("link", { name: n })).toBeInTheDocument();
  });

  it("still renders a 403 gracefully when the viewer opens an admin URL", async () => {
    mockApi({ "GET /api/v1/me": json(me("viewer")) });
    renderApp("/w/local/audit");
    expect(await screen.findByText(/does not allow this/)).toBeInTheDocument();
  });

  it("renders a server 403 clearly", async () => {
    mockApi({ "GET /api/v1/me": json(me("admin")), "GET /api/v1/workspaces/local/audit-events": problem(403, "Forbidden") });
    renderApp("/w/local/audit");
    expect(await screen.findByText(/does not allow this/)).toBeInTheDocument();
  });

  it("redirects old Phase 3 URLs to the local workspace", async () => {
    mockApi({ "GET /api/v1/me": json(me()), "GET /api/v1/workspaces/local/clusters/c1": json({ id: "c1", name: "k", bootstrapServers: "x:1", securityProtocol: "PLAINTEXT", credentialSummary: null, isSandbox: false, createdAt: "2026-12-01T10:00:00Z", updatedAt: "2026-12-01T10:00:00Z" }), "GET /api/v1/workspaces/local/clusters/c1/topics": empty });
    renderApp("/clusters/c1/topics");
    await waitFor(() => expect(loc()).toBe("/w/local/clusters/c1/topics"));
  });

  it("offers to create a first workspace when there is none", async () => {
    mockApi({ "GET /api/v1/me": json({ user, workspaces: [] }) });
    renderApp("/");
    expect(await screen.findByRole("heading", { name: "Create your first workspace" })).toBeInTheDocument();
  });

  it("validates the slug and creates a workspace", async () => {
    const f = mockApi({
      "GET /api/v1/me": json({ user, workspaces: [] }),
      "POST /api/v1/workspaces": json({ id: "w2", slug: "my-team", name: "My Team", createdAt: "2026-12-01T10:00:00Z" }, 201),
      "GET /api/v1/workspaces/my-team/clusters": empty,
    });
    renderApp("/");
    await userEvent.type(await screen.findByLabelText("Name"), "My Team");
    expect(screen.getByLabelText("Slug")).toHaveValue("my-team");
    await userEvent.clear(screen.getByLabelText("Slug"));
    await userEvent.type(screen.getByLabelText("Slug"), "Bad Slug!");
    expect(screen.getByText(/lowercase letters, digits and hyphens/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create workspace" })).toBeDisabled();
    await userEvent.clear(screen.getByLabelText("Slug"));
    await userEvent.type(screen.getByLabelText("Slug"), "my-team");
    await userEvent.click(screen.getByRole("button", { name: "Create workspace" }));
    await waitFor(() => expect(loc()).toBe("/w/my-team"));
    expect(body(calls(f, "POST")[0]!)).toEqual({ slug: "my-team", name: "My Team" });
  });

  it("lists memberships in the switcher", async () => {
    mockApi({ "GET /api/v1/me": json(me("admin", ["local", "acme"])), "GET /api/v1/workspaces/local/clusters": empty });
    renderApp("/w/local");
    await userEvent.click(await screen.findByRole("button", { name: "Switch workspace" }));
    const menu = await screen.findByRole("menu");
    expect(within(menu).getAllByRole("menuitem")).toHaveLength(3);
    expect(within(menu).getByRole("menuitem", { name: "Create workspace…" })).toBeInTheDocument();
  });
});

describe("members", () => {
  const members = (role2 = "viewer") =>
    json({
      items: [
        { user, role: "owner", joinedAt: "2026-12-01T10:00:00Z" },
        { user: { id: "u-2", email: "bob@example.com", displayName: "<img src=x onerror=alert(1)>" }, role: role2, joinedAt: "2026-12-02T10:00:00Z" },
      ],
      nextCursor: null,
    });

  it("changes a role and offers owner only to owners; names render as text", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("owner")),
      "GET /api/v1/workspaces/local/members": members(),
      "PATCH /api/v1/workspaces/local/members/u-2": json({ user, role: "operator", joinedAt: "2026-12-02T10:00:00Z" }),
    });
    const { container } = renderApp("/w/local/members");
    const sel = await screen.findByLabelText("Role of <img src=x onerror=alert(1)>");
    expect(container.querySelector("img")).toBeNull();
    expect(within(sel).getAllByRole("option").map((o) => o.textContent)).toEqual(["viewer", "operator", "admin", "owner"]);
    await userEvent.selectOptions(sel, "operator");
    await waitFor(() => expect(calls(f, "PATCH")).toHaveLength(1));
    expect(body(calls(f, "PATCH")[0]!)).toEqual({ role: "operator" });
  });

  it("does not offer owner to an admin, and locks owner rows", async () => {
    mockApi({ "GET /api/v1/me": json(me("admin")), "GET /api/v1/workspaces/local/members": members() });
    renderApp("/w/local/members");
    const sel = await screen.findByLabelText(/Role of/);
    expect(within(sel).queryByRole("option", { name: "owner" })).toBeNull();
    expect(screen.queryByLabelText("Role of Ada Admin")).toBeNull();
  });

  it("explains the last-owner 409", async () => {
    mockApi({
      "GET /api/v1/me": json(me("owner")),
      "GET /api/v1/workspaces/local/members": members("owner"),
      "PATCH /api/v1/workspaces/local/members/u-2": problem(409, "Conflict"),
    });
    renderApp("/w/local/members");
    await userEvent.selectOptions(await screen.findByLabelText(/Role of <img/), "admin");
    expect(await screen.findByText(/needs at least one owner/)).toBeInTheDocument();
  });

  it("confirms before removing, and shows a 409 inside the dialog", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("owner")),
      "GET /api/v1/workspaces/local/members": members(),
      "DELETE /api/v1/workspaces/local/members/u-2": problem(409, "Conflict"),
    });
    renderApp("/w/local/members");
    await userEvent.click(await screen.findByRole("button", { name: /^Remove / }));
    expect(calls(f, "DELETE")).toHaveLength(0);
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(within(dialog).getByRole("button", { name: "Remove" }));
    expect(await within(dialog).findByText(/at least one owner/)).toBeInTheDocument();
  });

  it("lets a viewer see members without controls", async () => {
    mockApi({ "GET /api/v1/me": json(me("viewer")), "GET /api/v1/workspaces/local/members": members() });
    renderApp("/w/local/members");
    expect(await screen.findByText("bob@example.com")).toBeInTheDocument();
    expect(screen.queryByRole("combobox")).toBeNull();
    expect(screen.queryByRole("button", { name: /Remove/ })).toBeNull();
  });
});

describe("invites", () => {
  const created = { id: "i-1", role: "viewer", note: "for bob", createdBy: user, createdAt: "2026-12-01T10:00:00Z", expiresAt: "2026-12-08T10:00:00Z", token: "SECRETTOKEN123456789012", url: "/invite/SECRETTOKEN123456789012" };

  it("shows the invite URL once and drops it when the dialog closes", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/invites": json({ items: [] }),
      "POST /api/v1/workspaces/local/invites": json(created, 201),
    });
    renderApp("/w/local/invites");
    await userEvent.click(await screen.findByRole("button", { name: "Create invite" }));
    let dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText(/Note/), "for bob");
    await userEvent.click(within(dialog).getByRole("button", { name: "Create invite" }));
    const field = await within(dialog).findByLabelText("Invite link");
    expect(field).toHaveAttribute("readonly");
    expect((field as HTMLInputElement).value).toBe(`${window.location.origin}/invite/SECRETTOKEN123456789012`);
    expect(within(dialog).getByText(/won't see this link again/)).toBeInTheDocument();
    await userEvent.click(within(dialog).getByRole("button", { name: "Copy" }));
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith(`${window.location.origin}/invite/SECRETTOKEN123456789012`);
    expect(body(calls(f, "POST")[0]!)).toEqual({ role: "viewer", note: "for bob" });
    await userEvent.click(within(dialog).getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(document.body.textContent).not.toContain("SECRETTOKEN");
    await userEvent.click(screen.getByRole("button", { name: "Create invite" }));
    dialog = await screen.findByRole("dialog");
    expect(within(dialog).queryByLabelText("Invite link")).toBeNull();
    expect(JSON.stringify({ ...localStorage })).not.toContain("SECRETTOKEN");
  });

  it("lists and revokes invites", async () => {
    const { token: _t, url: _u, ...listed } = created;
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/invites": json({ items: [listed] }),
      "DELETE /api/v1/workspaces/local/invites/i-1": json(null, 204),
    });
    renderApp("/w/local/invites");
    expect(await screen.findByText("for bob")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /Revoke invite/ }));
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Revoke" }));
    await waitFor(() => expect(calls(f, "DELETE")).toHaveLength(1));
  });
});

describe("api keys", () => {
  const FULL = "sc_abc123_SUPERSECRETVALUE";
  const key = { id: "k-1", name: "ci", prefix: "sc_abc123", role: "operator", createdBy: user, createdAt: "2026-12-01T10:00:00Z", expiresAt: null, lastUsedAt: null, revokedAt: null };

  it("shows the key once, never stores it, never offers owner", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/api-keys": json({ items: [key, { ...key, id: "k-2", name: "old", revokedAt: "2026-12-02T10:00:00Z" }], nextCursor: null }),
      "POST /api/v1/workspaces/local/api-keys": json({ ...key, key: FULL }, 201),
    });
    renderApp("/w/local/api-keys");
    expect(await screen.findByText("revoked")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Create API key" }));
    const dialog = await screen.findByRole("dialog");
    const role = within(dialog).getByLabelText("Role");
    expect(within(role).getAllByRole("option").map((o) => o.textContent)).toEqual(["viewer", "operator", "admin"]);
    await userEvent.type(within(dialog).getByLabelText("Name"), "ci");
    await userEvent.selectOptions(role, "operator");
    await userEvent.click(within(dialog).getByRole("button", { name: "Create key" }));
    const field = await within(dialog).findByLabelText("API key");
    expect((field as HTMLInputElement).value).toBe(FULL);
    expect(within(dialog).getByText(/won't see this key again/)).toBeInTheDocument();
    expect(body(calls(f, "POST")[0]!)).toEqual({ name: "ci", role: "operator", expiresInDays: 90 });
    expect(JSON.stringify({ ...localStorage, ...sessionStorage })).not.toContain("sc_");
    await userEvent.click(within(dialog).getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(document.body.textContent).not.toContain("SUPERSECRETVALUE");
    expect(Object.keys(localStorage)).toEqual(["streamcore.lastWorkspace"]);
  });

  it("sends null expiry when the field is empty and offers revoke only for active keys", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("owner")),
      "GET /api/v1/workspaces/local/api-keys": json({ items: [key, { ...key, id: "k-2", name: "old", revokedAt: "2026-12-02T10:00:00Z" }], nextCursor: null }),
      "POST /api/v1/workspaces/local/api-keys": json({ ...key, key: FULL }, 201),
      "DELETE /api/v1/workspaces/local/api-keys/k-1": json(null, 204),
    });
    renderApp("/w/local/api-keys");
    expect(await screen.findByRole("button", { name: "Revoke ci" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Revoke old" })).toBeNull();
    await userEvent.click(screen.getByRole("button", { name: "Create API key" }));
    const dialog = await screen.findByRole("dialog");
    expect(within(within(dialog).getByLabelText("Role")).queryByRole("option", { name: "owner" })).toBeNull();
    await userEvent.type(within(dialog).getByLabelText("Name"), "x");
    await userEvent.clear(within(dialog).getByLabelText(/Expires in/));
    await userEvent.click(within(dialog).getByRole("button", { name: "Create key" }));
    await within(dialog).findByLabelText("API key");
    expect(body(calls(f, "POST")[0]!).expiresInDays).toBeNull();
  });

  it("revokes with confirmation", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/api-keys": json({ items: [key], nextCursor: null }),
      "DELETE /api/v1/workspaces/local/api-keys/k-1": json(null, 204),
    });
    renderApp("/w/local/api-keys");
    await userEvent.click(await screen.findByRole("button", { name: "Revoke ci" }));
    expect(calls(f, "DELETE")).toHaveLength(0);
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Revoke" }));
    await waitFor(() => expect(calls(f, "DELETE")).toHaveLength(1));
  });
});

describe("audit", () => {
  const ev = (id: number, details: Record<string, unknown>, label = "ada@example.com") => ({ id, at: "2026-12-01T10:00:00Z", actorType: "user", actorId: "u-1", actorLabel: label, action: "cluster.created", target: "cluster:c1", details });

  it("renders events as text only, filters, and verifies the chain", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/audit-events": json({ items: [ev(2, { note: "<b onmouseover=alert(1)>x</b>", n: 1 }, "<script>alert(1)</script>")], nextCursor: null }),
      "POST /api/v1/workspaces/local/audit-events/verification": json({ ok: false, checked: 1234, firstBrokenId: 77 }),
    });
    const { container } = renderApp("/w/local/audit");
    expect(await screen.findByText(/"note": "<b onmouseover=alert\(1\)>x<\/b>"/)).toBeInTheDocument();
    expect(screen.getByText("<script>alert(1)</script>")).toBeInTheDocument();
    expect(container.querySelector("b, script")).toBeNull();
    await userEvent.type(screen.getByLabelText("Action"), "cluster.created");
    await userEvent.click(screen.getByRole("button", { name: "Filter" }));
    await waitFor(() => expect(calls(f, "GET").some((c) => c.url.searchParams.get("action") === "cluster.created")).toBe(true));
    await userEvent.click(screen.getByRole("button", { name: "Verify chain" }));
    expect(await screen.findByText(/Chain broken at event/)).toHaveTextContent("77");
    expect(screen.getByText(/Chain broken/)).toHaveTextContent("1,234");
    expect(calls(f, "POST")[0]!.init.method).toBe("POST");
  });

  it("reports an intact chain and loads older events with the cursor", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me("admin")),
      "GET /api/v1/workspaces/local/audit-events": (url) =>
        url.searchParams.get("cursor") === "c2" ? json({ items: [ev(1, {})], nextCursor: null }) : json({ items: [ev(2, {})], nextCursor: "c2" }),
      "POST /api/v1/workspaces/local/audit-events/verification": json({ ok: true, checked: 2, firstBrokenId: null }),
    });
    renderApp("/w/local/audit");
    await userEvent.click(await screen.findByRole("button", { name: "Load older events" }));
    await waitFor(() => expect(screen.getAllByText("cluster.created")).toHaveLength(2));
    await userEvent.click(screen.getByRole("button", { name: "Verify chain" }));
    expect(await screen.findByText(/Chain intact/)).toHaveTextContent("2 events checked");
    expect(f).toBeTruthy();
  });
});
