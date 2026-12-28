import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { slugify, SLUG_PATTERN } from "@/components/WorkspaceForms";
import { labVerdict } from "@/components/labBits";
import { summarize } from "@/pages/AuditPage";
import { json, me, mockApi, problem, renderApp, user, ws } from "@/test/helpers";

const W = "/api/v1/workspaces/local";
const at = "2026-12-01T10:00:00Z";
const settings = { requireSecondApprover: false, payloadMinRole: "viewer", warning: null };

describe("workspace slug suggestion", () => {
  it("keeps the base letter of accented letters", () => {
    expect(slugify("Team Béta !")).toBe("team-beta");
    expect(slugify("Équipe São Paulo")).toBe("equipe-sao-paulo");
  });
  it("never suggests something the server refuses because of the cut at 40", () => {
    const slug = slugify(`${"a".repeat(39)} bee`);
    expect(slug).toBe("a".repeat(39));
    expect(slug).toMatch(SLUG_PATTERN);
  });
});

describe("guardrail checkboxes", () => {
  const show = (patch: () => Promise<Response>) => {
    const f = mockApi({
      "GET /api/v1/me": json(me("owner")),
      [`GET ${W}/settings`]: json(settings),
      [`PATCH ${W}/settings`]: patch,
    });
    renderApp("/w/local/settings");
    return f;
  };
  const box = async () => within(await screen.findByRole("region", { name: "Guardrails" })).findByRole("checkbox", { name: /second admin/i });

  it("changes at once, says it is saving, then says saved", async () => {
    let answer!: (r: Response) => void;
    show(() => new Promise<Response>((resolve) => (answer = resolve)));
    const checkbox = await box();
    await userEvent.click(checkbox);
    expect(checkbox).toBeChecked();
    expect(checkbox).toBeDisabled();
    expect(screen.getByText("Saving…")).toHaveAttribute("aria-live", "polite");
    answer(json({ ...settings, requireSecondApprover: true }));
    expect(await screen.findByText("Saved")).toBeInTheDocument();
    expect(checkbox).toBeChecked();
    expect(checkbox).toBeEnabled();
  });

  it("goes back and says why when the server refuses", async () => {
    let answer!: (r: Response) => void;
    show(() => new Promise<Response>((resolve) => (answer = resolve)));
    const checkbox = await box();
    await userEvent.click(checkbox);
    expect(checkbox).toBeChecked();
    answer(problem(500, "Broken"));
    expect(await screen.findByText(/^Not saved\./)).toHaveAttribute("role", "alert");
    expect(checkbox).not.toBeChecked();
    expect(screen.queryByText("Saved")).not.toBeInTheDocument();
  });
});

describe("confirmation after a destructive action", () => {
  it("names the deleted workspace on the page it lands on", async () => {
    mockApi({
      "GET /api/v1/me": json(me("owner", ["local", "scratch"])),
      "GET /api/v1/workspaces/scratch/settings": json(settings),
      "DELETE /api/v1/workspaces/scratch": new Response(null, { status: 204 }),
      [`GET ${W}/clusters`]: json({ items: [], nextCursor: null }),
    });
    renderApp("/w/scratch/settings");
    await userEvent.click(await screen.findByRole("button", { name: "Delete workspace" }));
    await userEvent.type(screen.getByLabelText("Type the workspace name"), "scratch");
    await userEvent.click(screen.getByRole("button", { name: "Delete this workspace" }));
    expect(await screen.findByText("Workspace scratch was deleted.")).toBeInTheDocument();
  });

  it("says which member was removed", async () => {
    const other = { id: "u-2", email: "bob@example.com", displayName: "Bob" };
    mockApi({
      "GET /api/v1/me": json(me("owner")),
      [`GET ${W}/members`]: json({ items: [{ user: other, role: "viewer", joinedAt: at }], nextCursor: null }),
      [`DELETE ${W}/members/u-2`]: new Response(null, { status: 204 }),
    });
    renderApp("/w/local/members");
    await userEvent.click(await screen.findByRole("button", { name: "Remove Bob" }));
    await userEvent.click(screen.getByRole("button", { name: "Remove" }));
    expect(await screen.findByText("Bob was removed from this workspace.")).toBeInTheDocument();
  });

  it("says where you went after leaving a workspace", async () => {
    mockApi({
      "GET /api/v1/me": json(me("admin", ["local", "acme"])),
      "GET /api/v1/workspaces/acme/members": json({ items: [{ user, role: "admin", joinedAt: at }], nextCursor: null }),
      [`DELETE /api/v1/workspaces/acme/members/${user.id}`]: new Response(null, { status: 204 }),
      [`GET ${W}/clusters`]: json({ items: [], nextCursor: null }),
    });
    renderApp("/w/acme/members");
    await userEvent.click(await screen.findByRole("button", { name: `Leave workspace as ${user.displayName}` }));
    await userEvent.click(screen.getByRole("button", { name: "Leave" }));
    expect(await screen.findByText(`You left ${ws("acme").name}.`)).toBeInTheDocument();
  });

  it("says which API key was revoked", async () => {
    const key = { id: "k-1", name: "ci", prefix: "sc_abc", role: "viewer", createdBy: user, createdAt: at, expiresAt: null, lastUsedAt: null, revokedAt: null };
    mockApi({
      "GET /api/v1/me": json(me("owner")),
      [`GET ${W}/api-keys`]: json({ items: [key], nextCursor: null }),
      [`DELETE ${W}/api-keys/k-1`]: new Response(null, { status: 204 }),
    });
    renderApp("/w/local/api-keys");
    await userEvent.click(await screen.findByRole("button", { name: "Revoke ci" }));
    await userEvent.click(screen.getByRole("button", { name: "Revoke" }));
    expect(await screen.findByText("API key ci revoked.")).toBeInTheDocument();
  });
});

describe("audit log rows", () => {
  const event = (id: number, extra: object) => ({
    id, at, actorType: "user", actorId: "u-1", actorLabel: user.email, action: "replay.planned",
    target: `00000000-0000-0000-0000-00000000000${id}`, targetLabel: null, details: {}, ...extra,
  });

  it("summarizes details in one line, taking the topic of a nested object", () => {
    expect(summarize({ source: { topic: "orders.DLQ", partition: 0 }, target: { topic: "orders" }, records: 3, note: null, extra: "x" }))
      .toBe("source: orders.DLQ · target: orders · records: 3");
    expect(summarize({ big: "y".repeat(80) })).toBe(`big: ${"y".repeat(39)}…`);
  });

  it("shows the target's name, marks a deleted one, and keeps the JSON collapsed", async () => {
    mockApi({
      "GET /api/v1/me": json(me("admin")),
      [`GET ${W}/audit-events`]: json({
        items: [event(1, { targetLabel: "orders.DLQ → orders", details: { records: 3 } }), event(2, { targetLabel: "deleted" })],
        nextCursor: null,
      }),
    });
    renderApp("/w/local/audit");
    expect(await screen.findByText("orders.DLQ → orders")).toBeInTheDocument();
    expect(screen.getByText("deleted")).toBeInTheDocument();
    expect(screen.getByText("records: 3")).toBeInTheDocument();
    const details = screen.getByText(/"records": 3/).closest("details")!;
    expect(details).not.toHaveAttribute("open");
  });
});

describe("lab result wording", () => {
  it("reads a failure with seeded bugs as the expected result", () => {
    expect(labVerdict("failed", 1)).toEqual({ tone: "ok", text: "Failed as expected — the checker caught the seeded bugs." });
    expect(labVerdict("failed", 0)?.tone).toBe("danger");
    expect(labVerdict("passed", 0)?.tone).toBe("ok");
    expect(labVerdict("passed", 2)?.tone).toBe("danger");
    expect(labVerdict("error", 1)).toBeNull();
    expect(labVerdict("running", 1)).toBeNull();
  });
});

describe("narrow screens", () => {
  it("gives every cell of the cluster list a column name for the card layout, and wraps the navigation", async () => {
    mockApi({
      "GET /api/v1/me": json(me("owner")),
      [`GET ${W}/clusters`]: json({
        items: [{ id: "c-1", name: "main", bootstrapServers: "kafka:9092", securityProtocol: "PLAINTEXT", credentialSummary: null, isSandbox: true, createdAt: at }],
        nextCursor: null,
      }),
    });
    renderApp("/w/local");
    const table = await screen.findByRole("table");
    expect(table).toHaveClass("stacked");
    expect(within(table).getByText("kafka:9092").closest("td")).toHaveAttribute("data-label", "Bootstrap servers");
    expect(screen.getByRole("navigation", { name: "Workspace" })).toHaveClass("flex-wrap");
    expect(screen.getByText(/StreamCore can write to one when asked/)).toBeInTheDocument();
    await waitFor(() => expect(screen.queryByText(/read-only/)).not.toBeInTheDocument());
  });
});
