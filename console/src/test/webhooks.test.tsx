import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it } from "vitest";
import type { Role } from "@/api/types";
import { calls, json, me, mockApi, renderApp, user } from "./helpers";

const hook = {
  id: "w-1",
  name: "ops",
  url: "https://example.com/hook",
  format: "json",
  events: ["lab.run_finished"],
  enabled: true,
  createdAt: "2026-12-28T10:00:00Z",
  lastDeliveryStatus: "failed",
};
const delivery = {
  id: "d-1",
  event: "lab.run_finished",
  status: "failed",
  attempts: 6,
  nextAttemptAt: null,
  lastStatusCode: 500,
  lastError: "HTTP 500",
  createdAt: "2026-12-28T10:00:00Z",
  deliveredAt: null,
};
const BASE = "/api/v1/workspaces/local/webhooks";

const api = (role: Role) =>
  mockApi({
    "GET /api/v1/me": json(me(role)),
    "GET /api/v1/workspaces/local/members": json({ items: [{ user, role, joinedAt: "2026-12-01T10:00:00Z" }], nextCursor: null }),
    "GET /api/v1/workspaces/local/settings": json({ requireSecondApprover: false, payloadMinRole: "viewer", warning: null }),
    [`GET ${BASE}`]: json({ items: [hook], nextCursor: null }),
    [`POST ${BASE}`]: json({ webhook: hook, secret: "whsec_shown-once" }, 201),
    [`PATCH ${BASE}/w-1`]: json({ ...hook, enabled: false }),
    [`POST ${BASE}/w-1/test`]: json({ deliveryId: "d-2" }, 202),
    [`GET ${BASE}/w-1/deliveries`]: json({ items: [delivery], nextCursor: null }),
  });

describe("webhooks", () => {
  it("creates one and shows the secret until the dialog closes", async () => {
    const f = api("admin");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Webhooks" });
    await userEvent.click(within(section).getByRole("button", { name: "Add webhook" }));
    const dialog = await screen.findByRole("dialog");
    await userEvent.type(within(dialog).getByLabelText(/name/i), "ops");
    await userEvent.type(within(dialog).getByLabelText(/^url/i), "https://example.com/hook");
    await userEvent.click(within(dialog).getByRole("checkbox", { name: /lab run/i }));
    await userEvent.click(within(dialog).getByRole("button", { name: "Create webhook" }));
    expect(await within(dialog).findByDisplayValue("whsec_shown-once")).toBeInTheDocument();
    expect(JSON.parse(String(calls(f, "POST")[0]?.init.body))).toEqual({
      name: "ops",
      format: "json",
      events: ["lab.run_finished"],
      url: "https://example.com/hook",
    });
    await userEvent.click(within(dialog).getByRole("button", { name: "Done" }));
    await waitFor(() => expect(screen.queryByDisplayValue("whsec_shown-once")).not.toBeInTheDocument());
  });

  it("sends a test, disables and lists deliveries", async () => {
    const f = api("admin");
    renderApp("/w/local/settings");
    const section = await screen.findByRole("region", { name: "Webhooks" });
    await userEvent.click(await within(section).findByRole("button", { name: "Send test to ops" }));
    expect(await within(section).findByText("HTTP 500")).toBeInTheDocument();
    await userEvent.click(within(section).getByRole("button", { name: "Disable ops" }));
    await waitFor(() => expect(calls(f, "PATCH")).toHaveLength(1));
    expect(JSON.parse(String(calls(f, "PATCH")[0]?.init.body))).toEqual({ enabled: false });
    expect(calls(f, "POST")[0]?.url.pathname).toBe(`${BASE}/w-1/test`);
  });

  it("is not shown to an operator", async () => {
    const f = api("operator");
    renderApp("/w/local/settings");
    await screen.findByRole("region", { name: "Guardrails" });
    expect(screen.queryByRole("region", { name: "Webhooks" })).not.toBeInTheDocument();
    expect(calls(f).some((c) => c.url.pathname === BASE)).toBe(false);
  });
});
