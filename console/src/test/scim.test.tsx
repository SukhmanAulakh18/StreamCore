import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { ScimSection } from "@/components/ScimSection";
import type { Role } from "@/api/types";
import { calls, json, mockApi, renderAs, user } from "./helpers";

const SECRET = `scim_${"s".repeat(43)}`;
const token = { id: "t-1", prefix: "scim_abcd1234", createdBy: user, createdAt: "2026-12-01T10:00:00Z", lastUsedAt: null, revokedAt: null };
const group = { groupId: "g-1", displayName: "Engineering", role: null, members: 2 };
const base = "/api/v1/workspaces/local/scim";

const api = (tokens: unknown[], providers: unknown[] = [{ id: "corp", displayName: "Corp ID" }]) =>
  mockApi({
    "GET /api/v1/auth/providers": json({ items: providers }),
    [`GET ${base}/tokens`]: json({ items: tokens }),
    [`POST ${base}/tokens`]: json({ ...token, token: SECRET }, 201),
    [`GET ${base}/group-roles`]: json({ items: [group] }),
    [`PUT ${base}/group-roles`]: json({ ...group, role: "operator" }),
  });
const show = (role: Role) => renderAs(role, <ScimSection />, "/w/local/members", "/w/:ws/members");

describe("provisioning section", () => {
  it("shows the base URL and a new token once", async () => {
    api([]);
    const u = userEvent.setup();
    show("owner");
    expect(screen.getByText(`${window.location.origin}/scim/v2`)).toBeInTheDocument();
    await u.click(await screen.findByRole("button", { name: "Create SCIM token" }));
    expect(await screen.findByDisplayValue(SECRET)).toBeInTheDocument();
    await u.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByDisplayValue(SECRET)).not.toBeInTheDocument());
    expect(document.body.textContent).not.toContain(SECRET);
    expect(screen.queryByText(/cannot sign in/)).not.toBeInTheDocument();
  });

  it("lets only an owner manage the token", async () => {
    api([token]);
    show("admin");
    expect(await screen.findByText("scim_abcd1234")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Revoke|Create/ })).not.toBeInTheDocument();
  });

  it("warns when no single sign-on provider is configured", async () => {
    api([], []);
    show("owner");
    expect(await screen.findByText(/they cannot sign in/)).toBeInTheDocument();
  });

  it("maps a group to a role", async () => {
    const f = api([token]);
    const u = userEvent.setup();
    show("admin");
    await u.selectOptions(await screen.findByLabelText("Role of group Engineering"), "operator");
    await waitFor(() => expect(calls(f, "PUT")).toHaveLength(1));
    expect(JSON.parse(String(calls(f, "PUT")[0]!.init.body))).toEqual({ groupId: "g-1", role: "operator" });
  });
});
