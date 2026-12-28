import { screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { AccessTokensSection } from "@/components/AccessTokensSection";
import type { Membership } from "@/api/types";
import { user } from "./fixtures";
import { json, mockFetch, renderRoute } from "./helpers";

const membership = (role: Membership["role"]) => ({ workspace: { id: "w-1", slug: "local", name: "Local" }, role }) as Membership;
const token = {
  id: "t-1",
  name: "laptop",
  prefix: "sct_abcd1234",
  role: "viewer",
  user,
  createdAt: "2026-01-01T00:00:00Z",
  expiresAt: "2999-01-01T00:00:00Z",
  lastUsedAt: null,
  revokedAt: null,
};
const SECRET = `sct_${"s".repeat(43)}`;

const show = (role: Membership["role"]) => renderRoute(<AccessTokensSection workspaces={[membership(role)]} />, "/account", "/account");
type Call = [unknown, RequestInit | undefined];

describe("access tokens", () => {
  it("lists tokens with prefix, role and last use", async () => {
    mockFetch(() => json({ items: [token], nextCursor: null }));
    show("viewer");
    expect(await screen.findByText("sct_abcd1234")).toBeInTheDocument();
    expect(screen.getByText("laptop")).toBeInTheDocument();
    expect(screen.getByText("never")).toBeInTheDocument();
  });

  it("shows a new token once and forgets it when the dialog closes", async () => {
    const fetch = mockFetch((_url, init) =>
      init.method === "POST" ? json({ ...token, token: SECRET }, 201) : json({ items: [], nextCursor: null }),
    );
    const u = userEvent.setup();
    show("operator");
    await u.click(await screen.findByRole("button", { name: "Create token" }));
    await u.type(screen.getByLabelText("Name"), "laptop");
    await u.click(screen.getByRole("button", { name: "Create token" }));
    expect(await screen.findByDisplayValue(SECRET)).toBeInTheDocument();
    expect(screen.getByText(/You will not see it again/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Copy" })).toBeInTheDocument();
    const post = (fetch.mock.calls as unknown as Call[]).find((c) => c[1]?.method === "POST");
    expect(JSON.parse(post?.[1]?.body as string)).toEqual({ name: "laptop", role: "viewer", expiresInDays: 30 });
    const config = (screen.getByLabelText("Use with an AI assistant") as HTMLTextAreaElement).value;
    expect(JSON.parse(config)).toEqual({
      mcpServers: {
        streamcore: { type: "http", url: `${window.location.origin}/mcp`, headers: { Authorization: `Bearer ${SECRET}` } },
      },
    });
    expect(screen.getByRole("button", { name: "Copy config" })).toBeInTheDocument();
    await u.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByDisplayValue(SECRET)).not.toBeInTheDocument());
    expect(document.body.textContent).not.toContain(SECRET);
  });

  it("revokes only after confirmation", async () => {
    const fetch = mockFetch((_url, init) => (init.method === "DELETE" ? json(null, 204) : json({ items: [token], nextCursor: null })));
    const u = userEvent.setup();
    show("viewer");
    await u.click(await screen.findByRole("button", { name: "Revoke laptop" }));
    const deletes = () => (fetch.mock.calls as unknown as Call[]).filter((c) => c[1]?.method === "DELETE");
    expect(deletes()).toHaveLength(0);
    await u.click(screen.getByRole("button", { name: "Revoke" }));
    await waitFor(() => expect(deletes()).toHaveLength(1));
    expect(String(deletes()[0]?.[0])).toContain("/api/v1/workspaces/local/tokens/t-1");
  });
});
