import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, expect, it, vi } from "vitest";
import { ReplayDialog } from "@/components/ReplayDialog";
import { TopicsPage } from "@/pages/TopicsPage";
import { calls, json, me, mockApi, problem, renderApp, renderAs, ws } from "./helpers";
import { prod, sandbox } from "./fixtures";

const W = "/api/v1/workspaces/local";
const page = (items: unknown[] = []) => json({ items, nextCursor: null });
const topic = (name: string) => ({ name, partitionCount: 3, replicationFactor: 1, internal: false, messageCount: 0, dlq: "no" });
const body = (f: ReturnType<typeof mockApi>, method: string) => JSON.parse(calls(f, method)[0]!.init.body as string) as unknown;

describe("creating a topic", () => {
  const mocks = (cluster = sandbox) => ({
    [`GET ${W}/clusters/${cluster.id}`]: json(cluster),
    [`GET ${W}/clusters/${cluster.id}/topics`]: page(),
    [`POST ${W}/clusters/${cluster.id}/topics`]: json(topic("copies"), 201),
  });
  const render = (role: "operator" | "admin" | "viewer", id = sandbox.id) =>
    renderAs(role, <TopicsPage />, `/w/local/clusters/${id}`, "/w/:ws/clusters/:clusterId");

  it("sends only the settings chosen", async () => {
    const f = mockApi(mocks());
    render("operator");
    await userEvent.click(await screen.findByRole("button", { name: "Create topic" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.type(within(dlg).getByLabelText("Topic name"), "copies");
    await userEvent.click(within(dlg).getByRole("button", { name: "Create topic" }));
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(f, "POST")).toEqual({ name: "copies", partitions: 3, replicationFactor: 1, configs: {} });
  });

  it("on a production cluster needs an admin and the name typed again", async () => {
    mockApi(mocks(prod));
    const operator = render("operator", prod.id);
    await screen.findByText("No topics on this cluster");
    expect(screen.queryByRole("button", { name: "Create topic" })).not.toBeInTheDocument();
    operator.unmount();

    const f = mockApi(mocks(prod));
    render("admin", prod.id);
    await userEvent.click(await screen.findByRole("button", { name: "Create topic" }));
    const dlg = await screen.findByRole("dialog");
    await userEvent.type(within(dlg).getByLabelText("Topic name"), "copies");
    const submit = within(dlg).getByRole("button", { name: "Create topic" });
    expect(submit).toBeDisabled();
    await userEvent.type(within(dlg).getByLabelText("Type the topic name again"), "copies");
    await userEvent.click(submit);
    await waitFor(() => expect(calls(f, "POST")).toHaveLength(1));
    expect(body(f, "POST")).toMatchObject({ confirmTopic: "copies" });
  });

  it("is offered in the replay target picker, which selects the new topic without planning anything", async () => {
    const f = mockApi({ ...mocks(), [`GET ${W}/clusters`]: page([sandbox]), [`GET ${W}/clusters/${sandbox.id}/topics`]: page([topic("orders")]) });
    renderAs("operator", <ReplayDialog ws="local" prefill={{ clusterId: sandbox.id, topic: "orders", partition: 0, from: 0, to: 1 }} onClose={vi.fn()} />, "/", "/");
    const replay = await screen.findByRole("dialog", { name: "Replay events" });
    const target = within(replay).getByLabelText("Target topic");
    await userEvent.type(target, "copies");
    await within(replay).findByText("The target cluster has no topic with this name.");
    await userEvent.click(within(replay).getByRole("button", { name: "Create topic…" }));
    const create = await screen.findByRole("dialog", { name: "Create topic" });
    expect(within(create).getByLabelText("Topic name")).toHaveValue("copies");
    await userEvent.click(within(create).getByRole("button", { name: "Create topic" }));
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "Create topic" })).not.toBeInTheDocument());
    expect(target).toHaveValue("copies");
    expect(calls(f, "POST").map((c) => c.url.pathname)).toEqual([`${W}/clusters/${sandbox.id}/topics`]);
  });
});

describe("account editing", () => {
  const mocks = (hasPassword: boolean) => ({
    "GET /api/v1/me": json(me("owner")),
    "GET /api/v1/auth/providers": page(),
    "GET /api/v1/auth/identities": json({ items: [], hasPassword }),
    "PATCH /api/v1/me": json({ id: "u-1", email: "new@example.com", displayName: "Ada Admin" }),
  });

  it("asks for the password only for a new email", async () => {
    const f = mockApi(mocks(true));
    renderApp("/account");
    const form = await screen.findByRole("form", { name: "Profile" });
    expect(within(form).queryByLabelText("Password to confirm the new email")).not.toBeInTheDocument();
    await userEvent.clear(within(form).getByLabelText("Email"));
    await userEvent.type(within(form).getByLabelText("Email"), "new@example.com");
    await userEvent.type(within(form).getByLabelText("Password to confirm the new email"), "secret-password-1");
    await userEvent.click(within(form).getByRole("button", { name: "Save changes" }));
    await within(form).findByText("Saved.");
    expect(body(f, "PATCH")).toEqual({ email: "new@example.com", currentPassword: "secret-password-1" });
  });

  it("does not offer a new email to an account without a password", async () => {
    mockApi(mocks(false));
    renderApp("/account");
    const form = await screen.findByRole("form", { name: "Profile" });
    expect(within(form).getByLabelText("Email")).toBeDisabled();
  });
});

describe("deleting a workspace", () => {
  const mocks = (role: "owner" | "admin") => ({
    "GET /api/v1/me": json(me(role, ["local", "other"])),
    "GET /api/v1/auth/providers": page(),
    [`GET ${W}/settings`]: json({ requireSecondApprover: false, payloadMinRole: "operator", requireSso: false, requireMfa: false, modelProposals: false, warning: null }),
    [`GET ${W}/webhooks`]: json({ items: [], nextCursor: null, hostsAllowed: false }),
    [`GET ${W}/scim/tokens`]: page(),
    [`GET ${W}/scim/group-roles`]: page(),
    "GET /api/v1/workspaces/other": json({ workspace: ws("other"), role }),
    "GET /api/v1/workspaces/other/clusters": page(),
  });
  const open = async () => {
    const zone = await screen.findByRole("region", { name: "Danger zone" });
    await userEvent.click(within(zone).getByRole("button", { name: "Delete workspace" }));
    return screen.findByRole("dialog");
  };

  it("needs the name typed, then leaves the workspace", async () => {
    const f = mockApi({ ...mocks("owner"), [`DELETE ${W}`]: json(null, 204) });
    renderApp("/w/local/settings");
    const dlg = await open();
    const submit = within(dlg).getByRole("button", { name: "Delete this workspace" });
    expect(submit).toBeDisabled();
    await userEvent.type(within(dlg).getByLabelText("Type the workspace name"), "Local");
    await userEvent.click(submit);
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/w/other"));
    expect(body(f, "DELETE")).toEqual({ confirmName: "Local" });
  });

  it("shows why the server refused", async () => {
    mockApi({ ...mocks("owner"), [`DELETE ${W}`]: problem(409, "Conflict", { detail: "A replay is running." }) });
    renderApp("/w/local/settings");
    const dlg = await open();
    await userEvent.type(within(dlg).getByLabelText("Type the workspace name"), "Local");
    await userEvent.click(within(dlg).getByRole("button", { name: "Delete this workspace" }));
    expect(await within(dlg).findByRole("alert")).toHaveTextContent("A replay is running.");
  });

  it("is not offered to an admin", async () => {
    mockApi(mocks("admin"));
    renderApp("/w/local/settings");
    await screen.findByRole("region", { name: "Guardrails" });
    expect(screen.queryByRole("region", { name: "Danger zone" })).not.toBeInTheDocument();
  });
});
