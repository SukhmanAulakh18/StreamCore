import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { browser } from "@/api/session";
import type { Role } from "@/api/types";
import { calls, json, me, mockApi, problem, renderApp, user } from "./helpers";

beforeEach(() => {
  localStorage.clear();
});
afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

const providers = json({ items: [{ id: "corp", displayName: "Corp ID" }] });
const none = json({ items: [] });
const identity = { id: "i-1", providerId: "corp", providerName: "Corp ID", email: "ada@corp.example", createdAt: "2026-12-01T10:00:00Z", lastLoginAt: null };

describe("login page", () => {
  it("offers a sign-in link per provider", async () => {
    mockApi({ "GET /api/v1/auth/providers": providers });
    renderApp("/login");
    expect(await screen.findByRole("link", { name: "Sign in with Corp ID" })).toHaveAttribute("href", "/oauth2/authorization/corp");
  });

  it("is unchanged when no provider is configured", async () => {
    const f = mockApi({ "GET /api/v1/auth/providers": none });
    renderApp("/login");
    await waitFor(() => expect(calls(f).length).toBeGreaterThan(0));
    expect(screen.queryByRole("link", { name: /Sign in with/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("explains a refusal from its code and never shows the code's text", async () => {
    mockApi({ "GET /api/v1/auth/providers": providers });
    renderApp("/login?sso=account_exists");
    expect(await screen.findByRole("alert")).toHaveTextContent("Sign in with your password");
  });

  it("answers an unknown code with the general message", async () => {
    mockApi({ "GET /api/v1/auth/providers": providers });
    renderApp("/login?sso=%3Cb%3Eboom");
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Single sign-on failed. Try again.");
    expect(alert).not.toHaveTextContent("boom");
  });
});

describe("account page", () => {
  const api = (identities: unknown, extra: Parameters<typeof mockApi>[0] = {}) =>
    mockApi({
      "GET /api/v1/me": json(me()),
      "GET /api/v1/auth/providers": providers,
      "GET /api/v1/auth/identities": json(identities),
      ...extra,
    });

  it("lists identities, unlinks one and shows why the server refused", async () => {
    const f = api({ items: [identity], hasPassword: true }, { "DELETE /api/v1/auth/identities/i-1": problem(409, "Conflict", { detail: "This is your only way to sign in, so it cannot be unlinked." }) });
    renderApp("/account");
    const section = await screen.findByRole("region", { name: "Single sign-on" });
    expect(await within(section).findByText("ada@corp.example")).toBeInTheDocument();
    await userEvent.click(within(section).getByRole("button", { name: "Unlink Corp ID" }));
    expect(await within(section).findByRole("alert")).toHaveTextContent("only way to sign in");
    expect(calls(f, "DELETE")).toHaveLength(1);
  });

  it("links by asking the server where to send the browser", async () => {
    const assign = vi.spyOn(browser, "assign").mockImplementation(() => {});
    api({ items: [], hasPassword: true }, { "POST /api/v1/auth/identities/corp/link": json({ redirectUrl: "/oauth2/authorization/corp" }) });
    renderApp("/account");
    await userEvent.click(await screen.findByRole("button", { name: "Link Corp ID" }));
    await waitFor(() => expect(assign).toHaveBeenCalledWith("/oauth2/authorization/corp"));
  });

  it("has no password form for an account without a password", async () => {
    api({ items: [identity], hasPassword: false });
    renderApp("/account");
    await screen.findByRole("region", { name: "Single sign-on" });
    expect(screen.queryByRole("heading", { name: "Change password" })).not.toBeInTheDocument();
    expect(screen.getByText(user.email, { selector: "dd" })).toBeInTheDocument();
  });
});

describe("require single sign-on setting", () => {
  const settings = { requireSecondApprover: false, payloadMinRole: "viewer", requireSso: false, warning: null };
  const api = (role: Role) =>
    mockApi({
      "GET /api/v1/me": json(me(role)),
      "GET /api/v1/auth/providers": providers,
      "GET /api/v1/workspaces/local/members": json({ items: [{ user, role, joinedAt: "2026-12-01T10:00:00Z" }], nextCursor: null }),
      "GET /api/v1/workspaces/local/settings": json(settings),
      "PATCH /api/v1/workspaces/local/settings": json({ ...settings, requireSso: true }),
    });

  it("lets an owner turn it on", async () => {
    const f = api("owner");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Guardrails" });
    await userEvent.click(await within(section).findByRole("checkbox", { name: "Require single sign-on" }));
    await waitFor(() => expect(within(section).getByRole("checkbox", { name: "Require single sign-on" })).toBeChecked());
    expect(JSON.parse(String(calls(f, "PATCH")[0]!.init.body))).toEqual({ requireSso: true });
  });

  it("does not offer it to an admin", async () => {
    api("admin");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Guardrails" });
    await within(section).findByRole("checkbox", { name: /second admin/ });
    expect(within(section).queryByRole("checkbox", { name: "Require single sign-on" })).not.toBeInTheDocument();
  });
});
