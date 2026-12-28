import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { api } from "@/api/client";
import { safeNext } from "@/api/session";
import { calls, headerOf, json, me, mockApi, mockFetch, problem, renderApp, ws } from "./helpers";

beforeEach(() => {
  localStorage.clear();
});
afterEach(() => {
  vi.unstubAllGlobals();
  document.cookie = "XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/";
});

const empty = json({ items: [], nextCursor: null });
const loc = () => screen.getByTestId("location").textContent;

describe("csrf", () => {
  it("sends X-XSRF-TOKEN on mutations (current cookie value) but not on GET", async () => {
    const f = mockFetch(() => json({}));
    document.cookie = "XSRF-TOKEN=first-value; path=/";
    await api.getMe();
    await api.createCluster("local", { name: "a", bootstrapServers: "x:1" });
    document.cookie = "XSRF-TOKEN=rotated%2Bvalue; path=/";
    await api.deleteCluster("local", "c1");
    await api.updateMember("local", "u", "viewer");
    const [get, post, del, patch] = calls(f);
    expect(headerOf(get!.init, "X-XSRF-TOKEN")).toBeUndefined();
    expect(headerOf(post!.init, "X-XSRF-TOKEN")).toBe("first-value");
    expect(headerOf(del!.init, "X-XSRF-TOKEN")).toBe("rotated+value");
    expect(headerOf(patch!.init, "X-XSRF-TOKEN")).toBe("rotated+value");
    expect(post!.init.credentials).toBe("same-origin");
    expect(get!.init.credentials).toBe("same-origin");
  });

  it("uses the workspace slug in the path", async () => {
    const f = mockFetch(() => json({ items: [], nextCursor: null }));
    await api.listClusters("acme-team");
    expect(calls(f)[0]!.url.pathname).toBe("/api/v1/workspaces/acme-team/clusters");
  });
});

describe("safeNext", () => {
  it.each([
    ["/w/local/clusters/1?x=1", "/w/local/clusters/1?x=1"],
    ["/invite/abc", "/invite/abc"],
    ["//evil.com", null],
    ["//evil.com/path", null],
    ["https://evil.com", null],
    ["http://localhost/x", null],
    ["javascript:alert(1)", null],
    ["/\\evil.com", null],
    ["/%0d%0a" + "\n", null],
    ["relative/path", null],
    ["", null],
    [null, null],
  ])("%j -> %j", (input, out) => {
    expect(safeNext(input as string | null)).toBe(out);
  });
});

describe("401 handling", () => {
  it("any 401 sends the user to /login with a safe next", async () => {
    mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/workspaces/local/clusters": problem(401, "Unauthorized"),
    });
    renderApp("/w/local");
    await waitFor(() => expect(loc()).toBe("/login?next=%2Fw%2Flocal"));
    expect(await screen.findByRole("heading", { name: "Sign in" })).toBeInTheDocument();
  });

  it("boot: /me 401 goes to /login keeping the path", async () => {
    mockApi({ "GET /api/v1/me": problem(401, "Unauthorized") });
    renderApp("/w/local/members");
    await waitFor(() => expect(loc()).toBe("/login?next=%2Fw%2Flocal%2Fmembers"));
  });
});

describe("login", () => {
  it("success redirects to the workspace from /me", async () => {
    const f = mockApi({
      "POST /api/v1/auth/login": json(me("admin", ["acme", "local"])),
      "GET /api/v1/me": json(me("admin", ["acme", "local"])),
      "GET /api/v1/workspaces/acme/clusters": empty,
    });
    renderApp("/login");
    await userEvent.type(screen.getByLabelText("Email"), "ada@example.com");
    await userEvent.type(screen.getByLabelText("Password"), "correct horse battery");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => expect(loc()).toBe("/w/acme"));
    const post = calls(f, "POST")[0]!;
    expect(JSON.parse(String(post.init.body))).toEqual({ email: "ada@example.com", password: "correct horse battery" });
    // No credentials in any URL.
    expect(calls(f).every((c) => !c.url.href.includes("battery"))).toBe(true);
  });

  it("remembers only the slug and prefers the last used workspace", async () => {
    localStorage.setItem("streamcore.lastWorkspace", "local");
    mockApi({ "GET /api/v1/me": json(me("viewer", ["acme", "local"])), "GET /api/v1/workspaces/local/clusters": empty });
    renderApp("/");
    await waitFor(() => expect(loc()).toBe("/w/local"));
    expect(localStorage.getItem("streamcore.lastWorkspace")).toBe("local");
    expect(localStorage.length).toBe(1);
  });

  it("ignores an unsafe next after login", async () => {
    mockApi({
      "POST /api/v1/auth/login": json(me()),
      "GET /api/v1/me": json(me()),
      "GET /api/v1/workspaces/local/clusters": empty,
    });
    renderApp("/login?next=//evil.com");
    await userEvent.type(screen.getByLabelText("Email"), "a@b.co");
    await userEvent.type(screen.getByLabelText("Password"), "pw");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => expect(loc()).toBe("/w/local"));
  });

  it("honours a safe next after login", async () => {
    mockApi({ "POST /api/v1/auth/login": json(me()), "GET /api/v1/me": json(me()), "GET /api/v1/workspaces/local/members": empty });
    renderApp("/login?next=%2Fw%2Flocal%2Fmembers");
    await userEvent.type(screen.getByLabelText("Email"), "a@b.co");
    await userEvent.type(screen.getByLabelText("Password"), "pw");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    await waitFor(() => expect(loc()).toBe("/w/local/members"));
  });

  it("shows wrong credentials and the 429 wait time", async () => {
    let n = 0;
    mockApi({
      "POST /api/v1/auth/login": () =>
        n++ === 0
          ? problem(401, "Unauthorized")
          : new Response(JSON.stringify({ type: "about:blank", title: "Too Many Requests", status: 429 }), { status: 429, headers: { "Content-Type": "application/problem+json", "Retry-After": "42" } }),
    });
    renderApp("/login");
    await userEvent.type(screen.getByLabelText("Email"), "a@b.co");
    await userEvent.type(screen.getByLabelText("Password"), "pw");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByText("Wrong email or password.")).toBeInTheDocument();
    expect(loc()).toBe("/login");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(await screen.findByText("Too many attempts, try again in 42 s.")).toBeInTheDocument();
  });

  it("uses the right autocomplete attributes", () => {
    mockApi({});
    renderApp("/login");
    expect(screen.getByLabelText("Email")).toHaveAttribute("autocomplete", "email");
    expect(screen.getByLabelText("Password")).toHaveAttribute("autocomplete", "current-password");
  });
});

describe("register", () => {
  const fill = async () => {
    await userEvent.type(screen.getByLabelText("Display name"), "Ada");
    await userEvent.type(screen.getByLabelText("Email"), "ada@example.com");
    await userEvent.type(screen.getByLabelText("Password"), "a very long password");
  };

  it("renders server field errors and states the length rule", async () => {
    mockApi({
      "POST /api/v1/auth/register": problem(400, "Validation failed", { errors: [{ field: "password", message: "is too common" }, { field: "email", message: "is not valid" }] }),
    });
    renderApp("/register");
    expect(screen.getByText(/12 to 128 characters/)).toBeInTheDocument();
    expect(screen.getByLabelText("Password")).toHaveAttribute("autocomplete", "new-password");
    await fill();
    await userEvent.click(screen.getByRole("button", { name: "Create account" }));
    expect(await screen.findByText("is too common")).toBeInTheDocument();
    expect(screen.getByText("is not valid")).toBeInTheDocument();
  });

  it("explains that registration is closed on 403", async () => {
    mockApi({ "POST /api/v1/auth/register": problem(403, "Forbidden") });
    renderApp("/register");
    await fill();
    await userEvent.click(screen.getByRole("button", { name: "Create account" }));
    expect(await screen.findByText(/Registration is closed/)).toBeInTheDocument();
    expect(screen.getByText(/invite link/)).toBeInTheDocument();
  });

  it("asks for the setup token when the server requires it and sends it", async () => {
    const f = mockApi({
      "GET /api/v1/auth/setup": json({ setupTokenRequired: true }),
      "POST /api/v1/auth/register": problem(403, "Forbidden"),
    });
    renderApp("/register");
    const token = await screen.findByLabelText("Setup token");
    await fill();
    const submit = screen.getByRole("button", { name: "Create account" });
    expect(submit).toBeDisabled();
    await userEvent.type(token, "wrong-token");
    await userEvent.click(submit);
    expect(await screen.findByText("The setup token is missing or not correct.")).toBeInTheDocument();
    expect(screen.queryByText(/Registration is closed/)).not.toBeInTheDocument();
    expect(JSON.parse(String(calls(f, "POST")[0]!.init.body))).toMatchObject({ setupToken: "wrong-token" });
  });

  it("shows no setup token field when none is required", async () => {
    const f = mockApi({ "GET /api/v1/auth/setup": json({ setupTokenRequired: false }) });
    renderApp("/register");
    await waitFor(() => expect(calls(f).some((c) => c.url.pathname === "/api/v1/auth/setup")).toBe(true));
    expect(screen.queryByLabelText("Setup token")).not.toBeInTheDocument();
  });

  it("sends the invite token and lands in the workspace", async () => {
    const f = mockApi({
      "POST /api/v1/auth/register": json(me("viewer", ["acme"]), 201),
      "GET /api/v1/me": json(me("viewer", ["acme"])),
      "GET /api/v1/workspaces/acme/clusters": empty,
    });
    renderApp("/register?invite=tok_abcdefghijklmnopqrstuvwxyz");
    await fill();
    await userEvent.click(screen.getByRole("button", { name: "Create account" }));
    await waitFor(() => expect(loc()).toBe("/w/acme"));
    expect(JSON.parse(String(calls(f, "POST")[0]!.init.body))).toMatchObject({ inviteToken: "tok_abcdefghijklmnopqrstuvwxyz", displayName: "Ada" });
  });
});

describe("invite page", () => {
  const token = "tok_abcdefghijklmnopqrstuvwxyz";
  const invitation = { workspaceName: "Acme Streams", role: "operator", expiresAt: "2026-12-30T10:00:00Z" };
  const preview = json({ ...invitation, signedIn: false });

  it("signed out: shows workspace and role and links to register with the token and login with next", async () => {
    const f = mockApi({ [`GET /api/v1/invites/${token}`]: preview, "GET /api/v1/me": problem(401, "Unauthorized") });
    renderApp(`/invite/${token}`);
    expect(await screen.findByText("Acme Streams")).toBeInTheDocument();
    expect(screen.getByText("operator")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: /Create an account/ })).toHaveAttribute("href", `/register?invite=${token}`);
    expect(screen.getByRole("link", { name: "Sign in" })).toHaveAttribute("href", `/login?next=${encodeURIComponent(`/invite/${token}`)}`);
    expect(loc()).toBe(`/invite/${token}`);
    expect(calls(f, "GET").map((c) => c.url.pathname).filter((u) => u === "/api/v1/me")).toEqual([]);
  });

  it("signed in: Join accepts and opens the workspace", async () => {
    const f = mockApi({
      [`GET /api/v1/invites/${token}`]: json({ ...invitation, signedIn: true }),
      [`POST /api/v1/invites/${token}`]: json({ workspace: ws("acme", "Acme Streams"), role: "operator" }),
      "GET /api/v1/me": json(me("owner", ["local", "acme"])),
      "GET /api/v1/workspaces/acme/clusters": empty,
    });
    renderApp(`/invite/${token}`);
    await userEvent.click(await screen.findByRole("button", { name: "Join" }));
    await waitFor(() => expect(loc()).toBe("/w/acme"));
    expect(calls(f, "POST")).toHaveLength(1);
  });

  it("shows a neutral message for an invalid invite", async () => {
    mockApi({ [`GET /api/v1/invites/${token}`]: problem(404, "Not found"), "GET /api/v1/me": problem(401, "Unauthorized") });
    renderApp(`/invite/${token}`);
    expect(await screen.findByText(/unknown, already used, revoked or expired/)).toBeInTheDocument();
  });
});

describe("account", () => {
  it("changes the password and signs out", async () => {
    const f = mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/workspaces/local/clusters": empty,
      "POST /api/v1/auth/password": json(null, 204),
      "POST /api/v1/auth/logout": json(null, 204),
    });
    renderApp("/account");
    expect(await screen.findByDisplayValue("ada@example.com")).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText("Current password"), "old password here");
    await userEvent.type(screen.getByLabelText("New password"), "brand new password");
    await userEvent.click(screen.getByRole("button", { name: "Change password" }));
    expect(await screen.findByText("Password changed.")).toBeInTheDocument();
    expect(JSON.parse(String(calls(f, "POST")[0]!.init.body))).toEqual({ currentPassword: "old password here", newPassword: "brand new password" });
    await userEvent.click(within(screen.getByRole("main")).getByRole("button", { name: "Sign out" }));
    await waitFor(() => expect(loc()).toBe("/login"));
  });
});
