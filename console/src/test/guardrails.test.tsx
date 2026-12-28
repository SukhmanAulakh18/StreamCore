import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import { EventDetails, EventRow } from "@/components/EventBrowser";
import { TBody, Table } from "@/components/ui/table";
import type { Role } from "@/api/types";
import { event, pl } from "./fixtures";
import { calls, json, me, mockApi, renderApp, renderRoute, user } from "./helpers";

const hiddenPayload = pl("", { text: null, sizeBytes: 12, redacted: true });
const hidden = event(7, { redacted: true, key: hiddenPayload, value: hiddenPayload, headers: [{ key: "trace-id", value: hiddenPayload }] });
const TEXT = "Payload hidden for your role";

describe("hidden payloads", () => {
  it("says so in a table row instead of showing an empty cell", () => {
    renderRoute(
      <Table>
        <TBody>
          <EventRow e={hidden} onOpen={() => {}} showError />
        </TBody>
      </Table>,
      "/",
      "/",
    );
    expect(screen.getAllByText(TEXT)).toHaveLength(3); // key, value, DLQ error
    expect(screen.queryByText("redacted")).not.toBeInTheDocument();
  });

  it("says so in the details for the key, the value and header values, and keeps header names and sizes", () => {
    renderRoute(<EventDetails event={hidden} onClose={() => {}} />, "/", "/");
    expect(screen.getAllByText(TEXT)).toHaveLength(3);
    expect(screen.getByText("trace-id")).toBeInTheDocument();
    expect(screen.getAllByText("12 B").length).toBeGreaterThan(0);
  });
});

describe("guardrail settings", () => {
  const settings = { requireSecondApprover: false, payloadMinRole: "viewer", warning: null };
  const api = (role: Role) =>
    mockApi({
      "GET /api/v1/me": json(me(role)),
      "GET /api/v1/workspaces/local/members": json({ items: [{ user, role, joinedAt: "2026-12-01T10:00:00Z" }], nextCursor: null }),
      "GET /api/v1/workspaces/local/settings": json(settings),
      "PATCH /api/v1/workspaces/local/settings": json({ ...settings, requireSecondApprover: true, warning: "Only one admin: wait for a second admin." }),
    });

  it("lets an owner turn the second approver on and shows the server's warning", async () => {
    const f = api("owner");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Guardrails" });
    await userEvent.click(await within(section).findByRole("checkbox", { name: /second admin/i }));
    await waitFor(() => expect(within(section).getByRole("status")).toHaveTextContent("Only one admin"));
    expect(within(section).getByRole("checkbox", { name: /second admin/i })).toBeChecked();
    const patch = calls(f, "PATCH")[0];
    expect(JSON.parse(String(patch?.init.body))).toEqual({ requireSecondApprover: true });
  });

  it("shows an admin the settings read-only, model proposals included", async () => {
    api("admin");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Guardrails" });
    expect(await within(section).findByRole("checkbox", { name: /second admin/i })).toBeDisabled();
    expect(within(section).getByRole("checkbox", { name: /propose replays/i })).toBeDisabled();
    expect(within(section).queryByRole("combobox")).not.toBeInTheDocument();
  });

  it("lets an owner turn model proposals on", async () => {
    const f = api("owner");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Guardrails" });
    await userEvent.click(await within(section).findByRole("checkbox", { name: /propose replays/i }));
    await waitFor(() => expect(calls(f, "PATCH")).toHaveLength(1));
    expect(JSON.parse(String(calls(f, "PATCH")[0]?.init.body))).toEqual({ modelProposals: true });
  });
});
