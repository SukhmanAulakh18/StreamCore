import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { ConsumerGroupDetail, OffsetReset } from "@/api/types";
import { GroupPage } from "@/pages/GroupPage";
import { OffsetResetDetailPage } from "@/pages/OffsetResetDetailPage";
import { OffsetResetsPage } from "@/pages/OffsetResetsPage";
import { prod, sandbox, user } from "./fixtures";
import { calls, headerOf, json, mockApi, renderAs } from "./helpers";

afterEach(() => vi.unstubAllGlobals());

const W = "/api/v1/workspaces/local";
const clusters = json({ items: [prod, sandbox], nextCursor: null });
const group: ConsumerGroupDetail = {
  groupId: "g1",
  state: "EMPTY",
  totalLag: 5,
  members: [],
  partitions: [
    { topic: "orders", partition: 0, committedOffset: 5, endOffset: 10, lag: 5 },
    { topic: "orders", partition: 1, committedOffset: 3, endOffset: 3, lag: 0 },
  ],
};
const reset = (extra: Partial<OffsetReset> = {}, production = false): OffsetReset => ({
  id: "11111111-2222-4333-8444-555555555555",
  status: "pending",
  clusterId: production ? prod.id : sandbox.id,
  group: "g1",
  topic: "orders",
  target: { kind: "latest" },
  reason: "poison record",
  plan: { production, skipped: 5, reread: 0, partitions: [{ partition: 0, currentOffset: 5, newOffset: 10, skipped: 5, reread: 0 }] },
  requestedBy: user,
  approvedBy: null,
  createdAt: "2027-01-01T10:00:00Z",
  updatedAt: "2027-01-01T10:00:00Z",
  expiresAt: "2027-01-02T10:00:00Z",
  error: null,
  proposedByModel: false,
  proposalReportId: null,
  ...extra,
});

describe("reset offsets from a group", () => {
  const page = () => renderAs("operator", <GroupPage />, "/w/local/clusters/c-sandbox/groups/g1", "/w/:ws/clusters/:clusterId/groups/:groupId");

  it("sends the chosen target and shows the plan before leaving the dialog", async () => {
    const f = mockApi({
      [`GET ${W}/clusters/c-sandbox/consumer-groups/g1`]: json(group),
      [`GET ${W}/clusters`]: clusters,
      [`POST ${W}/offset-resets`]: json(reset(), 201),
    });
    page();
    await userEvent.click(await screen.findByRole("button", { name: "Reset offsets" }));
    const dlg = await screen.findByRole("dialog", { name: "Reset offsets" });
    const create = within(dlg).getByRole("button", { name: "Create plan" });
    expect(create).toBeDisabled();
    await userEvent.click(within(dlg).getByLabelText("Partition 1"));
    await userEvent.type(within(dlg).getByLabelText("Reason"), "poison record");
    await userEvent.click(create);
    expect(await within(dlg).findByRole("button", { name: "Review request" })).toBeInTheDocument();
    expect(within(dlg).getByRole("table")).toHaveTextContent("10");
    const post = calls(f, "POST")[0]!;
    expect(JSON.parse(String(post.init.body))).toEqual({
      clusterId: "c-sandbox",
      group: "g1",
      topic: "orders",
      partitions: [0],
      target: { kind: "latest" },
      reason: "poison record",
    });
    expect(headerOf(post.init, "Idempotency-Key")).toMatch(/^[0-9a-f-]{16,}$/);
  });

  it("is not offered to a viewer", async () => {
    mockApi({ [`GET ${W}/clusters/c-sandbox/consumer-groups/g1`]: json(group) });
    renderAs("viewer", <GroupPage />, "/w/local/clusters/c-sandbox/groups/g1", "/w/:ws/clusters/:clusterId/groups/:groupId");
    await screen.findByText("Partition lag");
    expect(screen.queryByRole("button", { name: "Reset offsets" })).toBeNull();
  });
});

describe("offset reset pages", () => {
  const detail = (role: "operator" | "admin") =>
    renderAs(role, <OffsetResetDetailPage />, `/w/local/offset-resets/${reset().id}`, "/w/:ws/offset-resets/:offsetResetId");

  it("lists requests", async () => {
    mockApi({ [`GET ${W}/offset-resets`]: json({ items: [reset()], nextCursor: null }), [`GET ${W}/clusters`]: clusters });
    renderAs("viewer", <OffsetResetsPage />, "/w/local/offset-resets", "/w/:ws/offset-resets");
    expect(await screen.findByRole("link", { name: `Open offset reset ${reset().id}` })).toBeInTheDocument();
  });

  it("marks a model's proposal and approves a sandbox request without typing", async () => {
    const f = mockApi({
      [`GET ${W}/offset-resets/${reset().id}`]: json(reset({ proposedByModel: true, proposalReportId: "r-1" })),
      [`GET ${W}/clusters`]: clusters,
      [`POST ${W}/offset-resets/${reset().id}/approve`]: json(reset({ status: "applied", approvedBy: user })),
    });
    detail("operator");
    expect(await screen.findByRole("note")).toHaveTextContent("Proposed by the model (unverified)");
    await userEvent.click(screen.getByRole("button", { name: "Approve…" }));
    await userEvent.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Approve" }));
    expect(await screen.findByText("applied")).toBeInTheDocument();
    expect(calls(f, "POST")).toHaveLength(1);
    expect(screen.queryByRole("button", { name: "Withdraw this offset reset" })).toBeNull();
  });

  it("asks an admin to type the group id for production", async () => {
    const f = mockApi({
      [`GET ${W}/offset-resets/${reset().id}`]: json(reset({}, true)),
      [`GET ${W}/clusters`]: clusters,
      [`POST ${W}/offset-resets/${reset().id}/approve`]: json(reset({ status: "failed", error: "The group has 1 active members; stop them first." }, true)),
    });
    detail("admin");
    const approve = await screen.findByRole("button", { name: "Approve production offset reset" });
    expect(approve).toBeDisabled();
    await userEvent.type(screen.getByLabelText("Consumer group id"), "g1");
    await userEvent.click(approve);
    expect(await screen.findByRole("alert")).toHaveTextContent("active members");
    await waitFor(() => expect(JSON.parse(String(calls(f, "POST")[0]!.init.body))).toEqual({ confirmGroup: "g1" }));
  });
});
