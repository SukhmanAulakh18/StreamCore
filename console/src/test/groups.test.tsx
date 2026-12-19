import { screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { GroupPage } from "@/pages/GroupPage";
import { json, mockFetch, renderRoute } from "./helpers";

afterEach(() => vi.unstubAllGlobals());

describe("group detail", () => {
  it("sorts partitions by lag, highest first, and lists members", async () => {
    mockFetch(() =>
      json({
        groupId: "g1", state: "STABLE", totalLag: 35,
        members: [{ memberId: "m-1", clientId: "cli", host: "/10.0.0.1", assignments: [{ topic: "t", partition: 0 }] }],
        partitions: [
          { topic: "t", partition: 0, committedOffset: 10, endOffset: 15, lag: 5 },
          { topic: "t", partition: 1, committedOffset: 10, endOffset: 40, lag: 30 },
          { topic: "t", partition: 2, committedOffset: 10, endOffset: 10, lag: 0 },
        ],
      }),
    );
    renderRoute(<GroupPage />, "/w/local/clusters/c/groups/g1", "/w/:ws/clusters/:clusterId/groups/:groupId");
    const heading = await screen.findByText("Partition lag");
    const table = heading.closest("section")!.querySelector("table")!;
    const lags = within(table).getAllByRole("row").slice(1).map((r) => within(r).getAllByRole("cell")[4]!.textContent);
    expect(lags).toEqual(["30", "5", "0"]);
    expect(screen.getByText("m-1")).toBeInTheDocument();
    expect(screen.getByText("t-0")).toBeInTheDocument();
  });
});
