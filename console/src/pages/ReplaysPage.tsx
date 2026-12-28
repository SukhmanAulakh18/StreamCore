import { useInfiniteQuery } from "@tanstack/react-query";
import { useState } from "react";
import { Link } from "react-router";
import { api } from "@/api/client";
import type { ReplayStatus } from "@/api/types";
import { EnvBadge, REPLAY_STATUSES, ReplayStatusBadge } from "@/components/replayBits";
import { EmptyState, ErrorState, Loading, PageHeader } from "@/components/states";
import { Button } from "@/components/ui/button";
import { Select } from "@/components/ui/select";
import { Table, TBody, TD, TH, THead, TR } from "@/components/ui/table";
import { useAllClusters } from "@/lib/clusters";
import { fmtInt, fmtTime } from "@/lib/utils";
import { useWs } from "@/lib/workspace";

export function ReplaysPage() {
  const ws = useWs();
  const [status, setStatus] = useState<"" | ReplayStatus>("");
  const clusters = useAllClusters(ws);
  const q = useInfiniteQuery({
    queryKey: ["replays", ws, status],
    queryFn: ({ pageParam, signal }) => api.listReplays(ws, { ...(status ? { status } : {}), ...(pageParam ? { cursor: pageParam } : {}) }, signal),
    initialPageParam: "",
    getNextPageParam: (last) => last.nextCursor ?? undefined,
  });
  const items = q.data?.pages.flatMap((p) => p.items) ?? [];
  const name = (end: { clusterId: string; clusterName?: string }) =>
    clusters.data?.items.find((c) => c.id === end.clusterId)?.name ?? (end.clusterName ? `${end.clusterName} (deleted)` : "deleted cluster");
  return (
    <div>
      <PageHeader title="Replays" sub="Copy a range of records to another topic. Every replay is planned, approved and audited. Start one from the event browser of a topic.">
        <Select
          label="Filter by status"
          value={status}
          onValueChange={(v) => setStatus(v as "" | ReplayStatus)}
          options={[{ value: "", label: "All statuses" }, ...REPLAY_STATUSES.map((s) => ({ value: s, label: s }))]}
        />
      </PageHeader>
      {q.isPending ? (
        <Loading label="Loading replays" />
      ) : q.isError ? (
        <ErrorState error={q.error} onRetry={() => void q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState title={status ? `No ${status} replays` : "No replays yet"}>Open a topic, browse its events and choose Replay.</EmptyState>
      ) : (
        <>
          <Table>
            <THead>
              <TR>
                <TH>Status</TH>
                <TH>Source → target</TH>
                <TH className="text-right">Records</TH>
                <TH>Requested by</TH>
                <TH>Approved by</TH>
                <TH>Created</TH>
              </TR>
            </THead>
            <TBody>
              {items.map((j) => (
                <TR key={j.id}>
                  <TD>
                    <Link to={`/w/${encodeURIComponent(ws)}/replays/${encodeURIComponent(j.id)}`} className="font-medium text-accent underline-offset-4 hover:underline" aria-label={`Open replay ${j.id}`}>
                      <ReplayStatusBadge status={j.status} />
                    </Link>
                  </TD>
                  <TD className="font-mono text-xs">
                    <span className="break-all">
                      {name(j.source)} / {j.source.topic} / p{j.source.partition}
                    </span>
                    <span aria-hidden className="mx-1.5 text-muted">
                      →
                    </span>
                    <span className="break-all">
                      {name(j.target)} / {j.target.topic}
                    </span>{" "}
                    <EnvBadge production={j.plan.production} />
                  </TD>
                  <TD className="num text-right whitespace-nowrap">
                    {fmtInt(j.recordsDone)} / {fmtInt(j.plan.records)}
                  </TD>
                  <TD>{j.requestedBy.displayName}</TD>
                  <TD>{j.approvedBy ? j.approvedBy.displayName : <span className="text-muted">–</span>}</TD>
                  <TD className="num whitespace-nowrap text-muted">{fmtTime(j.createdAt)}</TD>
                </TR>
              ))}
            </TBody>
          </Table>
          {q.hasNextPage ? (
            <div className="mt-3">
              <Button disabled={q.isFetchingNextPage} onClick={() => void q.fetchNextPage()}>
                {q.isFetchingNextPage ? "Loading…" : "Load more"}
              </Button>
            </div>
          ) : null}
        </>
      )}
    </div>
  );
}
